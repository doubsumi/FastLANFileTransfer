using System.Buffers;
using System.Buffers.Binary;
using System.IO;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Threading.Channels;
using Microsoft.AspNetCore.Http;
using Qingzhou.Windows.Infrastructure.Transfers;

namespace Qingzhou.Windows.Infrastructure.Networking;

public sealed record RelayFileInfo(Guid FileId, string Name, long Size, DateTimeOffset ModifiedAt);

public sealed class RelayException : Exception
{
    public int StatusCode { get; }
    public string Code { get; }

    public RelayException(int statusCode, string code, string message) : base(message)
    {
        StatusCode = statusCode;
        Code = code;
    }
}

/// <summary>
/// In-memory registry of browser online sources plus the WebSocket relay that pulls chunks from
/// the uploader's browser only when a downloader reads them. Nothing here writes to disk.
/// </summary>
public sealed class BrowserRelayHub
{
    private const int ChunkBytes = RelayProtocol.ChunkBytes;
    private const int Window = RelayProtocol.Window;
    private const int MaxStreamsPerFile = 4;
    private const int MaxStreamsPerSession = 8;
    private const int MaxStreamsGlobal = 16;
    private const int MaxControlChars = 16 * 1024;
    private const int MaxFileNameChars = 1024;
    private static readonly TimeSpan StallTimeout = TimeSpan.FromSeconds(30);

    internal sealed class RelayEntry
    {
        public required RelaySession Session;
        public required string ClientId;
        public required Guid FileId;
        public required string Name;
        public required long Size;
        public required DateTimeOffset ModifiedAt;
        public int ActiveStreams;
        public readonly List<RelayStream> Streams = [];
    }

    internal sealed class RelaySession
    {
        public required WebSocket Socket;
        public required string RemoteAddress;
        public readonly SemaphoreSlim SendLock = new(1, 1);
        public readonly Dictionary<string, RelayEntry> FilesByClientId = new(StringComparer.Ordinal);
        public readonly Dictionary<uint, RelayStream> Streams = [];
        public bool HelloDone;
        public uint NextStreamId = 1;
    }

    internal sealed class RelayStream
    {
        public required uint StreamId;
        public required RelaySession Session;
        public required RelayEntry Entry;
        public readonly Channel<RelayEvent> Events = Channel.CreateUnbounded<RelayEvent>();
        public long NextRequestOffset;
        public long ExpectedDeliveryOffset;
        public long DeliveredBytes;
        public string? FailedCode;
        public bool Closed;
    }

    internal abstract record RelayEvent;
    internal sealed record DataEvent(long Offset, byte[] Buffer, int PayloadOffset, int PayloadLength) : RelayEvent;
    internal sealed record ErrorEvent(string Code, string? Message) : RelayEvent;

    private sealed class CloseSessionException : Exception
    {
        public WebSocketCloseStatus Status { get; }
        public CloseSessionException(WebSocketCloseStatus status, string reason) : base(reason) { Status = status; }
    }

    private sealed class RelaySendException : Exception
    {
        public RelaySendException(string message, Exception inner) : base(message, inner) { }
    }

    private readonly object gate = new();
    private readonly Dictionary<Guid, RelaySession> sessions = [];
    private readonly Dictionary<Guid, RelayEntry> entries = [];
    private int totalActiveStreams;

    public event EventHandler? Changed;

    public IReadOnlyList<RelayFileInfo> Files
    {
        get
        {
            lock (gate)
            {
                return entries.Values
                    .OrderBy(entry => entry.Name, StringComparer.CurrentCultureIgnoreCase)
                    .Select(entry => new RelayFileInfo(entry.FileId, entry.Name, entry.Size, entry.ModifiedAt))
                    .ToArray();
            }
        }
    }

    public bool Contains(Guid fileId)
    {
        lock (gate) return entries.ContainsKey(fileId);
    }

    private void RaiseChanged()
    {
        try { Changed?.Invoke(this, EventArgs.Empty); }
        catch
        {
            // UI listeners must never break relay state transitions.
        }
    }

    // ---------------------------------------------------------------------------------------------
    // WebSocket endpoint
    // ---------------------------------------------------------------------------------------------

    public async Task HandleAsync(HttpContext context)
    {
        if (!context.WebSockets.IsWebSocketRequest)
        {
            context.Response.StatusCode = 400;
            return;
        }
        var origin = context.Request.Headers.Origin.ToString();
        if (!string.IsNullOrEmpty(origin))
        {
            if (!Uri.TryCreate(origin, UriKind.Absolute, out var originUri) ||
                !string.Equals(originUri.Authority, context.Request.Host.Value, StringComparison.OrdinalIgnoreCase))
            {
                context.Response.StatusCode = 403;
                context.Response.ContentType = "application/json; charset=utf-8";
                await context.Response.WriteAsync("{\"error\":{\"code\":\"LAN_ACCESS_DENIED\",\"message\":\"仅允许同一局域网设备访问\"}}");
                return;
            }
        }
        using var socket = await context.WebSockets.AcceptWebSocketAsync();
        var session = new RelaySession
        {
            Socket = socket,
            RemoteAddress = context.Connection.RemoteIpAddress?.MapToIPv4().ToString() ?? string.Empty
        };
        var sessionKey = Guid.NewGuid();
        lock (gate) sessions[sessionKey] = session;
        var receiveBuffer = ArrayPool<byte>.Shared.Rent(ChunkBytes + 256);
        using var textBuffer = new MemoryStream();
        try
        {
            var close = false;
            while (!close && socket.State == WebSocketState.Open && !context.RequestAborted.IsCancellationRequested)
            {
                var result = await socket.ReceiveAsync(
                    new ArraySegment<byte>(receiveBuffer, 0, ChunkBytes + 256), context.RequestAborted);
                if (result.MessageType == WebSocketMessageType.Close) break;
                if (result.MessageType == WebSocketMessageType.Text)
                {
                    textBuffer.Write(receiveBuffer, 0, result.Count);
                    if (textBuffer.Length > MaxControlChars * 2L)
                    {
                        throw new CloseSessionException((WebSocketCloseStatus)4000, "control message too large");
                    }
                    if (!result.EndOfMessage) continue;
                    var text = Encoding.UTF8.GetString(textBuffer.GetBuffer(), 0, (int)textBuffer.Length);
                    textBuffer.SetLength(0);
                    try
                    {
                        await HandleTextAsync(session, text, context.RequestAborted);
                    }
                    catch (CloseSessionException)
                    {
                        throw;
                    }
                    catch (RelaySendException)
                    {
                        close = true;
                    }
                }
                else if (result.MessageType == WebSocketMessageType.Binary)
                {
                    var frameLength = textBuffer.Length + result.Count;
                    if (frameLength > ChunkBytes + 64)
                    {
                        throw new CloseSessionException((WebSocketCloseStatus)4000, "binary frame too large");
                    }
                    if (textBuffer.Length == 0 && result.EndOfMessage)
                    {
                        // Fast path: hand the rented receive buffer directly to the relay stream
                        // (no MemoryStream copy, no payload copy). Rent a fresh buffer afterwards.
                        if (HandleBinary(session, receiveBuffer, result.Count))
                        {
                            receiveBuffer = ArrayPool<byte>.Shared.Rent(ChunkBytes + 256);
                        }
                    }
                    else
                    {
                        textBuffer.Write(receiveBuffer, 0, result.Count);
                        if (!result.EndOfMessage) continue;
                        var total = (int)textBuffer.Length;
                        var frame = ArrayPool<byte>.Shared.Rent(total);
                        Buffer.BlockCopy(textBuffer.GetBuffer(), 0, frame, 0, total);
                        textBuffer.SetLength(0);
                        if (!HandleBinary(session, frame, total))
                        {
                            ArrayPool<byte>.Shared.Return(frame);
                        }
                    }
                }
                else
                {
                    textBuffer.SetLength(0);
                }
            }
        }
        catch (CloseSessionException closeException)
        {
            try
            {
                if (socket.State is WebSocketState.Open or WebSocketState.CloseReceived)
                {
                    await socket.CloseAsync(closeException.Status, closeException.Message, CancellationToken.None);
                }
            }
            catch { /* best-effort close */ }
        }
        catch (OperationCanceledException) { }
        catch (WebSocketException) { }
        catch (Exception)
        {
            // Connection-level failures are handled by cleanup below.
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(receiveBuffer);
            RemoveSession(session, RelayProtocol.SourceOffline);
            lock (gate) sessions.Remove(sessionKey);
            try
            {
                if (socket.State == WebSocketState.Open)
                {
                    await socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "closed", CancellationToken.None);
                }
            }
            catch { /* best-effort close */ }
        }
    }

    private static bool TryGetString(JsonElement obj, string name, out string value)
    {
        value = string.Empty;
        if (!obj.TryGetProperty(name, out var element) || element.ValueKind != JsonValueKind.String) return false;
        value = element.GetString() ?? string.Empty;
        return true;
    }

    private static bool TryGetLong(JsonElement obj, string name, out long value)
    {
        value = 0;
        if (!obj.TryGetProperty(name, out var element) || element.ValueKind != JsonValueKind.Number) return false;
        return element.TryGetInt64(out value);
    }

    private static bool TryGetInt(JsonElement obj, string name, out int value)
    {
        value = 0;
        if (!obj.TryGetProperty(name, out var element) || element.ValueKind != JsonValueKind.Number) return false;
        return element.TryGetInt32(out value);
    }

    private async Task HandleTextAsync(RelaySession session, string text, CancellationToken ct)
    {
        JsonDocument document;
        try { document = JsonDocument.Parse(text); }
        catch (JsonException) { throw new CloseSessionException((WebSocketCloseStatus)4000, "bad message"); }
        using (document)
        {
            var root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object || !TryGetString(root, "type", out var type))
            {
                throw new CloseSessionException((WebSocketCloseStatus)4000, "missing type");
            }
            switch (type)
            {
                case "hello":
                    await HandleHelloAsync(session, root, ct);
                    break;
                case "register":
                    await HandleRegisterAsync(session, root, ct);
                    break;
                case "unregister":
                    HandleUnregister(session, root);
                    break;
                case "stream_error":
                    HandleStreamError(session, root);
                    break;
                default:
                    throw new CloseSessionException((WebSocketCloseStatus)4000, "unknown type");
            }
        }
    }

    private async Task HandleHelloAsync(RelaySession session, JsonElement root, CancellationToken ct)
    {
        if (!root.TryGetProperty("protocol", out var protocolElement) ||
            protocolElement.ValueKind != JsonValueKind.Number ||
            !protocolElement.TryGetInt32(out var version))
        {
            throw new CloseSessionException((WebSocketCloseStatus)4000, "missing protocol");
        }
        if (version != 1)
        {
            throw new CloseSessionException((WebSocketCloseStatus)4001, "unsupported protocol");
        }
        lock (gate) session.HelloDone = true;
        var ack = JsonSerializer.Serialize(new
        {
            type = "hello_ack",
            protocol = 1,
            chunkBytes = ChunkBytes,
            window = Window,
            heartbeatMs = 10000
        });
        await SendTextAsync(session, ack, ct);
    }

    private async Task HandleRegisterAsync(RelaySession session, JsonElement root, CancellationToken ct)
    {
        lock (gate)
        {
            if (!session.HelloDone) throw new CloseSessionException((WebSocketCloseStatus)4000, "hello required");
        }
        if (!root.TryGetProperty("files", out var filesElement) || filesElement.ValueKind != JsonValueKind.Array)
        {
            throw new CloseSessionException((WebSocketCloseStatus)4000, "missing files");
        }
        var accepted = new List<object>();
        var errors = new List<object>();
        var batchIds = new HashSet<string>(StringComparer.Ordinal);
        var added = false;
        foreach (var fileElement in filesElement.EnumerateArray())
        {
            if (fileElement.ValueKind != JsonValueKind.Object)
            {
                errors.Add(new { clientId = (string?)null, code = "INVALID_REQUEST", message = "文件信息无效" });
                continue;
            }
            TryGetString(fileElement, "clientId", out var clientId);
            if (string.IsNullOrWhiteSpace(clientId) || clientId.Length > 128)
            {
                errors.Add(new { clientId, code = "INVALID_REQUEST", message = "文件标识无效" });
                continue;
            }
            if (!batchIds.Add(clientId))
            {
                errors.Add(new { clientId, code = "INVALID_REQUEST", message = "文件标识重复" });
                continue;
            }
            if (!TryGetString(fileElement, "name", out var rawName) || string.IsNullOrWhiteSpace(rawName) ||
                rawName.Length > MaxFileNameChars || rawName.Any(ch => ch < 0x20 || ch == 0x7F))
            {
                errors.Add(new { clientId, code = "INVALID_REQUEST", message = "文件名无效" });
                continue;
            }
            if (!TryGetLong(fileElement, "size", out var size) || size < 0)
            {
                errors.Add(new { clientId, code = "INVALID_REQUEST", message = "文件大小无效" });
                continue;
            }
            long modifiedAtMillis = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            if (fileElement.TryGetProperty("lastModified", out var modifiedElement) &&
                modifiedElement.ValueKind == JsonValueKind.Number &&
                modifiedElement.TryGetInt64(out var lastModified) && lastModified >= 0)
            {
                modifiedAtMillis = lastModified;
            }
            var safeName = WindowsFileStore.SanitizeName(rawName.Trim());
            if (string.IsNullOrWhiteSpace(safeName))
            {
                errors.Add(new { clientId, code = "INVALID_REQUEST", message = "文件名无效" });
                continue;
            }
            lock (gate)
            {
                if (session.FilesByClientId.ContainsKey(clientId))
                {
                    errors.Add(new { clientId, code = "INVALID_REQUEST", message = "文件标识重复" });
                    continue;
                }
                var entry = new RelayEntry
                {
                    Session = session,
                    ClientId = clientId,
                    FileId = Guid.NewGuid(),
                    Name = safeName,
                    Size = size,
                    ModifiedAt = DateTimeOffset.FromUnixTimeMilliseconds(modifiedAtMillis)
                };
                session.FilesByClientId[clientId] = entry;
                entries[entry.FileId] = entry;
                accepted.Add(new { clientId, fileId = entry.FileId, name = entry.Name, size = entry.Size });
                added = true;
            }
        }
        if (added) RaiseChanged();
        var response = JsonSerializer.Serialize(new { type = "registered", files = accepted, errors });
        await SendTextAsync(session, response, ct);
    }

    private void HandleUnregister(RelaySession session, JsonElement root)
    {
        if (!root.TryGetProperty("fileIds", out var idsElement) || idsElement.ValueKind != JsonValueKind.Array)
        {
            throw new CloseSessionException((WebSocketCloseStatus)4000, "missing fileIds");
        }
        var removed = false;
        lock (gate)
        {
            foreach (var element in idsElement.EnumerateArray())
            {
                if (element.ValueKind != JsonValueKind.String) continue;
                if (!Guid.TryParse(element.GetString(), out var fileId)) continue;
                if (!entries.TryGetValue(fileId, out var entry)) continue;
                if (!ReferenceEquals(entry.Session, session)) continue;
                RemoveEntryLocked(fileId, "UNREGISTERED");
                removed = true;
            }
        }
        if (removed) RaiseChanged();
    }

    private void HandleStreamError(RelaySession session, JsonElement root)
    {
        if (!TryGetInt(root, "streamId", out var streamId)) return;
        var code = TryGetString(root, "code", out var rawCode) && !string.IsNullOrWhiteSpace(rawCode)
            ? rawCode
            : RelayProtocol.SourceReadFailed;
        TryGetString(root, "message", out var message);
        var changed = false;
        lock (gate)
        {
            if (!session.Streams.TryGetValue((uint)streamId, out var stream)) return;
            stream.FailedCode = code;
            stream.Events.Writer.TryWrite(new ErrorEvent(code, message));
            if (code is RelayProtocol.FileChanged or "UNKNOWN_FILE")
            {
                RemoveEntryLocked(stream.Entry.FileId, code);
                changed = true;
            }
        }
        if (changed) RaiseChanged();
    }

    /// <summary>Parses one full binary frame; returns true when buffer ownership moved to a DataEvent.</summary>
    private bool HandleBinary(RelaySession session, byte[] bytes, int length)
    {
        if (length < 16) return false;
        var frame = bytes.AsSpan(0, length);
        var streamId = BinaryPrimitives.ReadUInt32BigEndian(frame.Slice(0, 4));
        var flags = frame[4];
        var offset = BinaryPrimitives.ReadInt64BigEndian(frame.Slice(8, 8));
        var payloadLength = length - 16;
        if (flags != 0 || payloadLength <= 0 || payloadLength > ChunkBytes)
        {
            AbortStreamById(session, streamId, RelayProtocol.ProtocolError);
            return false;
        }
        lock (gate)
        {
            if (!session.Streams.TryGetValue(streamId, out var stream)) return false;
            if (stream.Closed || stream.FailedCode is not null) return false;
            // Multiple pipelined reads may be in flight (Window > 1), so validate the response is
            // within the requested prefix and arrives in order rather than matching a single slot.
            var withinRequested = offset >= 0 && payloadLength <= ChunkBytes &&
                offset <= stream.NextRequestOffset - payloadLength;
            var matchesExpected = offset == stream.ExpectedDeliveryOffset;
            var withinFile = offset <= stream.Entry.Size - payloadLength;
            if (!withinRequested || !matchesExpected || !withinFile)
            {
                stream.FailedCode = RelayProtocol.FileChanged;
                stream.Events.Writer.TryWrite(new ErrorEvent(RelayProtocol.FileChanged, "文件分片顺序或大小不一致"));
                DetachStreamLocked(stream);
                return false;
            }
            stream.ExpectedDeliveryOffset = offset + payloadLength;
            stream.Events.Writer.TryWrite(new DataEvent(offset, bytes, 16, payloadLength));
            return true;
        }
    }

    private void AbortStreamById(RelaySession session, uint streamId, string code)
    {
        RelayStream? stream;
        lock (gate)
        {
            if (!session.Streams.TryGetValue(streamId, out stream)) return;
            stream.FailedCode = code;
            stream.Events.Writer.TryWrite(new ErrorEvent(code, null));
        }
        _ = FinishStreamAsync(stream, RelayProtocol.ProtocolError);
    }

    private async Task SendTextAsync(RelaySession session, string text, CancellationToken ct)
    {
        await session.SendLock.WaitAsync(ct);
        try
        {
            if (session.Socket.State != WebSocketState.Open)
            {
                throw new RelaySendException("socket is not open", new WebSocketException("not open"));
            }
            await session.Socket.SendAsync(Encoding.UTF8.GetBytes(text), WebSocketMessageType.Text, true, ct);
        }
        catch (RelaySendException)
        {
            throw;
        }
        catch (Exception exception) when (exception is WebSocketException or ObjectDisposedException or OperationCanceledException)
        {
            throw new RelaySendException("relay websocket send failed", exception);
        }
        finally
        {
            session.SendLock.Release();
        }
    }

    private async Task SendTextBestEffortAsync(RelaySession session, string text)
    {
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            await SendTextAsync(session, text, timeout.Token);
        }
        catch
        {
            // The browser connection is gone or closing; cleanup still proceeds.
        }
    }

    private void RemoveSession(RelaySession session, string code)
    {
        var changed = false;
        lock (gate)
        {
            var entryIds = entries.Values
                .Where(entry => ReferenceEquals(entry.Session, session))
                .Select(entry => entry.FileId)
                .ToArray();
            foreach (var entryId in entryIds)
            {
                RemoveEntryLocked(entryId, code);
                changed = true;
            }
            foreach (var stream in session.Streams.Values.ToArray())
            {
                stream.FailedCode = code;
                stream.Events.Writer.TryWrite(new ErrorEvent(code, null));
                DetachStreamLocked(stream);
            }
            session.Streams.Clear();
            session.FilesByClientId.Clear();
        }
        if (changed) RaiseChanged();
    }

    private void RemoveEntryLocked(Guid fileId, string code)
    {
        if (!entries.Remove(fileId, out var entry)) return;
        var session = entry.Session;
        session.FilesByClientId.Remove(entry.ClientId);
        foreach (var stream in entry.Streams.ToArray())
        {
            stream.FailedCode = code;
            stream.Events.Writer.TryWrite(new ErrorEvent(code, null));
            DetachStreamLocked(stream);
        }
        entry.Streams.Clear();
    }

    private void DetachStreamLocked(RelayStream stream)
    {
        if (stream.Closed) return;
        stream.Closed = true;
        stream.Session.Streams.Remove(stream.StreamId);
        stream.Entry.Streams.Remove(stream);
        stream.Entry.ActiveStreams = Math.Max(0, stream.Entry.ActiveStreams - 1);
        totalActiveStreams = Math.Max(0, totalActiveStreams - 1);
    }

    // ---------------------------------------------------------------------------------------------
    // Relay streams (download side)
    // ---------------------------------------------------------------------------------------------

    public async Task<ContentStream> OpenStreamAsync(Guid fileId, CancellationToken ct)
    {
        RelayStream stream;
        lock (gate)
        {
            if (!entries.TryGetValue(fileId, out var entry))
            {
                throw new RelayException(404, "FILE_NOT_FOUND", "文件不可用，可能上传者已关闭页面");
            }
            var session = entry.Session;
            if (entry.ActiveStreams >= MaxStreamsPerFile ||
                session.Streams.Count >= MaxStreamsPerSession ||
                totalActiveStreams >= MaxStreamsGlobal)
            {
                throw new RelayException(503, RelayProtocol.SourceBusy, "文件源正忙，请稍后重试");
            }
            var streamId = session.NextStreamId++;
            if (streamId == 0)
            {
                streamId = 1;
                session.NextStreamId = 2;
            }
            stream = new RelayStream
            {
                StreamId = streamId,
                Session = session,
                Entry = entry
            };
            entry.Streams.Add(stream);
            entry.ActiveStreams++;
            session.Streams[streamId] = stream;
            totalActiveStreams++;
        }
        if (stream.Entry.Size == 0)
        {
            return new ContentStream(this, stream, null);
        }
        try
        {
            for (var i = 0; i < Window; i++)
            {
                if (!await IssueNextReadAsync(stream, ct)) break;
            }
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(StallTimeout);
            RelayEvent first;
            try
            {
                first = await stream.Events.Reader.ReadAsync(timeout.Token);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                await FinishStreamAsync(stream, "SOURCE_TIMEOUT");
                throw new RelayException(502, RelayProtocol.SourceReadFailed, "文件源响应超时，请确认上传者页面仍保持打开");
            }
            switch (first)
            {
                case ErrorEvent error:
                    await FinishStreamAsync(stream, "SOURCE_ERROR");
                    throw MapSourceError(error);
                case DataEvent data:
                    return new ContentStream(this, stream, data);
                default:
                    await FinishStreamAsync(stream, "SOURCE_ERROR");
                    throw new RelayException(502, RelayProtocol.SourceReadFailed, "文件源读取失败");
            }
        }
        catch (RelayException)
        {
            throw;
        }
        catch (OperationCanceledException)
        {
            await FinishStreamAsync(stream, "CANCELLED");
            throw;
        }
        catch (Exception)
        {
            await FinishStreamAsync(stream, "SOURCE_ERROR");
            throw new RelayException(502, RelayProtocol.SourceReadFailed, "文件源读取失败");
        }
    }

    private static RelayException MapSourceError(ErrorEvent error) => error.Code switch
    {
        RelayProtocol.FileChanged => new RelayException(409, RelayProtocol.FileChanged, error.Message ?? "文件内容已变化，无法继续传输"),
        "UNKNOWN_FILE" => new RelayException(404, "FILE_NOT_FOUND", "文件不可用，可能上传者已关闭页面"),
        _ => new RelayException(502, RelayProtocol.SourceReadFailed, error.Message ?? "文件源读取失败，请确认上传者页面仍保持打开")
    };

    private async Task<bool> IssueNextReadAsync(RelayStream stream, CancellationToken ct)
    {
        string request;
        lock (gate)
        {
            if (stream.Closed || stream.FailedCode is not null) return false;
            var offset = stream.NextRequestOffset;
            var size = stream.Entry.Size;
            if (offset >= size) return false;
            var length = (int)Math.Min(ChunkBytes, size - offset);
            stream.NextRequestOffset = offset + length;
            request = JsonSerializer.Serialize(new
            {
                type = "read",
                streamId = stream.StreamId,
                fileId = stream.Entry.FileId.ToString(),
                offset,
                length
            });
        }
        try
        {
            await SendTextAsync(stream.Session, request, ct);
            return true;
        }
        catch (RelaySendException)
        {
            lock (gate)
            {
                stream.FailedCode = RelayProtocol.SourceOffline;
                stream.Events.Writer.TryWrite(new ErrorEvent(RelayProtocol.SourceOffline, "上传者连接已断开"));
            }
            return false;
        }
    }

    private async Task FinishStreamAsync(RelayStream stream, string abortReason)
    {
        string message;
        RelaySession session;
        lock (gate)
        {
            if (stream.Closed) return;
            session = stream.Session;
            var completed = stream.FailedCode is null && stream.DeliveredBytes >= stream.Entry.Size;
            DetachStreamLocked(stream);
            message = completed
                ? JsonSerializer.Serialize(new { type = "stream_complete", streamId = stream.StreamId })
                : JsonSerializer.Serialize(new { type = "abort_stream", streamId = stream.StreamId, reason = abortReason });
        }
        await SendTextBestEffortAsync(session, message);
    }

    public async Task CloseAllAsync()
    {
        List<RelaySession> snapshot;
        lock (gate)
        {
            foreach (var stream in sessions.Values.SelectMany(session => session.Streams.Values).ToArray())
            {
                stream.FailedCode = RelayProtocol.SourceOffline;
                stream.Events.Writer.TryWrite(new ErrorEvent(RelayProtocol.SourceOffline, "主机已停止共享"));
                DetachStreamLocked(stream);
            }
            snapshot = sessions.Values.Distinct().ToList();
            sessions.Clear();
            entries.Clear();
            totalActiveStreams = 0;
        }
        RaiseChanged();
        foreach (var session in snapshot)
        {
            try
            {
                if (session.Socket.State is WebSocketState.Open or WebSocketState.CloseReceived)
                {
                    using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(1));
                    await session.Socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "sharing stopped", timeout.Token);
                }
            }
            catch
            {
                // Host is shutting down; sockets are torn down with the server.
            }
        }
    }

    /// <summary>Read stream that pulls fixed-size chunks from the browser source on demand.</summary>
    public sealed class ContentStream : Stream
    {
        private readonly BrowserRelayHub hub;
        private readonly RelayStream stream;
        private byte[]? currentBuffer;
        private int currentChunkOffset;
        private int currentChunkLength;
        private int currentPos;
        private bool disposed;

        internal ContentStream(BrowserRelayHub hub, RelayStream stream, DataEvent? firstChunk)
        {
            this.hub = hub;
            this.stream = stream;
            if (firstChunk is not null)
            {
                currentBuffer = firstChunk.Buffer;
                currentChunkOffset = firstChunk.PayloadOffset;
                currentChunkLength = firstChunk.PayloadLength;
            }
        }

        public string FileName => stream.Entry.Name;
        public long ContentLength => stream.Entry.Size;

        public override bool CanRead => !disposed;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => stream.Entry.Size;
        public override long Position
        {
            get => stream.DeliveredBytes;
            set => throw new NotSupportedException();
        }

        public override int Read(byte[] buffer, int offset, int count) =>
            ReadAsync(buffer.AsMemory(offset, count), CancellationToken.None).AsTask().GetAwaiter().GetResult();

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            if (disposed) throw new ObjectDisposedException(nameof(ContentStream));
            if (buffer.Length == 0) return 0;
            if (currentBuffer is null)
            {
                if (stream.DeliveredBytes >= stream.Entry.Size) return 0;
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                timeout.CancelAfter(StallTimeout);
                RelayEvent value;
                try
                {
                    value = await stream.Events.Reader.ReadAsync(timeout.Token);
                }
                catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
                {
                    throw new IOException("relay source timeout");
                }
                switch (value)
                {
                    case ErrorEvent error:
                        throw new IOException($"relay source error: {error.Code}");
                    case DataEvent data:
                        currentBuffer = data.Buffer;
                        currentChunkOffset = data.PayloadOffset;
                        currentChunkLength = data.PayloadLength;
                        currentPos = 0;
                        break;
                }
            }
            var chunk = currentBuffer!;
            var available = currentChunkLength - currentPos;
            var count = Math.Min(buffer.Length, available);
            chunk.AsSpan(currentChunkOffset + currentPos, count).CopyTo(buffer.Span);
            currentPos += count;
            lock (hub.gate) stream.DeliveredBytes += count;
            if (currentPos >= currentChunkLength)
            {
                ReleaseCurrentBuffer();
                await hub.IssueNextReadAsync(stream, cancellationToken);
            }
            return count;
        }

        private void ReleaseCurrentBuffer()
        {
            var buffer = currentBuffer;
            currentBuffer = null;
            currentChunkOffset = 0;
            currentChunkLength = 0;
            currentPos = 0;
            if (buffer is not null) ArrayPool<byte>.Shared.Return(buffer);
        }

        private void DrainPendingBuffers()
        {
            ReleaseCurrentBuffer();
            while (stream.Events.Reader.TryRead(out var value))
            {
                if (value is DataEvent data) ArrayPool<byte>.Shared.Return(data.Buffer);
            }
        }

        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

        protected override void Dispose(bool disposing)
        {
            if (disposed) return;
            disposed = true;
            if (disposing)
            {
                DrainPendingBuffers();
                _ = hub.FinishStreamAsync(stream, "DOWNLOADER_ABORTED");
            }
            base.Dispose(disposing);
        }

        public override async ValueTask DisposeAsync()
        {
            if (disposed) return;
            disposed = true;
            DrainPendingBuffers();
            await hub.FinishStreamAsync(stream, "DOWNLOADER_ABORTED");
            GC.SuppressFinalize(this);
        }
    }

}

