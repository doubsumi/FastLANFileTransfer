using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Json;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.Extensions.Hosting;
using Qingzhou.Windows.Application;
using Qingzhou.Windows.Domain.Contracts;
using Qingzhou.Windows.Infrastructure.Transfers;

namespace Qingzhou.Windows.Infrastructure.Networking;

public sealed class LocalHttpHost : IAsyncDisposable
{
    private readonly SessionState session;
    private readonly Guid deviceId;
    private readonly string deviceName;
    private readonly IFileStore fileStore;
    private readonly BrowserRelayHub relayHub = new();
    private static readonly HttpClient WebPeerClient = LanHttpClientFactory.Create(TimeSpan.FromSeconds(2.5), maxConnections: 8);
    private readonly PeerRateLimiter rateLimiter = new();
    private WebApplication? app;
    public int Port { get; }
    public BrowserRelayHub RelayHub => relayHub;

    public LocalHttpHost(int port, SessionState session, Guid deviceId, string deviceName,
        IFileStore? fileStore = null)
    {
        Port = port;
        this.session = session;
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.fileStore = fileStore ?? new WindowsFileStore();
    }

    /// <summary>Browser public-channel URL on the primary private LAN address, or null when offline/unavailable.</summary>
    public string? BrowserUrl
    {
        get
        {
            var address = WindowsLanInterfaces.GetPrimaryAddress();
            return address is null ? null : $"http://{address}:{Port}/web/";
        }
    }

    public async Task StartAsync(CancellationToken cancellationToken)
    {
        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseKestrel(options => options.Limits.MaxRequestBodySize = null)
            .UseUrls($"http://0.0.0.0:{Port}");
        app = builder.Build();

        app.UseWebSockets(new WebSocketOptions { KeepAliveInterval = TimeSpan.FromSeconds(10) });
        app.Use(async (context, next) =>
        {
            var path = context.Request.Path;
            if (path.StartsWithSegments("/api/v1/public") ||
                path.StartsWithSegments("/api/v1/device") ||
                path.StartsWithSegments("/api/v1/files") ||
                path.StartsWithSegments("/api/v1/download-requests") ||
                path.StartsWithSegments("/api/v1/web"))
            {
                context.Response.Headers.AccessControlAllowOrigin = "*";
                if (HttpMethods.IsOptions(context.Request.Method))
                {
                    context.Response.Headers.AccessControlAllowMethods = "GET, POST, OPTIONS";
                    context.Response.Headers.AccessControlAllowHeaders = "Content-Type, X-Qingzhou-Invite";
                    context.Response.StatusCode = 204;
                    return;
                }
            }
            // Interaction-frequency limit per source IP only: one token per HTTP request at the
            // start; streaming transfers are never slowed or interrupted mid-body.
            var remoteKey = context.Connection.RemoteIpAddress?.MapToIPv4().ToString() ?? "unknown";
            if (!rateLimiter.Allow(remoteKey))
            {
                context.Response.StatusCode = 429;
                context.Response.Headers["Retry-After"] = "1";
                context.Response.ContentType = "application/json; charset=utf-8";
                await context.Response.WriteAsync(
                    "{\"error\":{\"code\":\"RATE_LIMITED\",\"message\":\"请求过于频繁，请稍后重试\"}}",
                    context.RequestAborted);
                return;
            }
            await next();
        });

        app.MapGet("/api/v1/device", () => Results.Ok(new
        {
            protocolVersion = 1,
            deviceId,
            deviceName,
            platform = "windows",
            appVersion = "0.1.7"
        }));

        app.MapGet("/api/v1/files", () => FileListResult(
            session.PublishedFiles
                .Select(file => new FileItem(
                    file.FileId, file.Name, file.Size, file.ModifiedAt,
                    file.Visibility == FileVisibility.Public ? "public" : "private"))));

        app.MapGet("/api/v1/public/files", () =>
        {
            var files = session.PublishedFiles
                .Where(file => file.Visibility == FileVisibility.Public)
                .Select(file => new FileItem(file.FileId, file.Name, file.Size, file.ModifiedAt, "public"))
                .Concat(relayHub.Files.Select(file => new FileItem(file.FileId, file.Name, file.Size, file.ModifiedAt, "public")));
            return FileListResult(files);
        });

        app.Map("/api/v1/browser-source", relayHub.HandleAsync);
        app.MapGet("/api/v1/web/files", (Delegate)HandleWebFilesAsync);
        app.MapGet("/api/v1/web/devices", () =>
        {
            var devices = new List<object>
            {
                new
                {
                    deviceId = deviceId.ToString(), deviceName, platform = "windows", local = true, baseUrl = ""
                }
            };
            foreach (var device in session.Devices.OrderBy(item => item.Name, StringComparer.CurrentCultureIgnoreCase))
            {
                devices.Add(new
                {
                    deviceId = device.DeviceId.ToString(),
                    deviceName = device.Name,
                    platform = device.Platform == DevicePlatform.Windows ? "windows" : "android",
                    local = false,
                    baseUrl = $"http://{device.Address}:{device.HttpPort}"
                });
            }
            return Results.Ok(new { devices });
        });

        app.MapPost("/api/v1/download-requests", async (HttpContext context) =>
        {
            DownloadRequestRequest? request;
            try
            {
                request = await JsonSerializer.DeserializeAsync<DownloadRequestRequest>(context.Request.Body,
                    new JsonSerializerOptions(JsonSerializerDefaults.Web), context.RequestAborted);
            }
            catch (JsonException)
            {
                return JsonError(400, "INVALID_REQUEST", "下载申请内容无效");
            }
            if (request is null || request.FileId == Guid.Empty ||
                !IsValidRequestId(request.RequestId) || !IsValidRequestId(request.RequesterDeviceId) ||
                string.IsNullOrWhiteSpace(request.RequesterDeviceName) || request.RequesterDeviceName.Trim().Length > 128)
            {
                return JsonError(400, "INVALID_REQUEST", "下载申请内容无效");
            }
            var remote = context.Connection.RemoteIpAddress?.MapToIPv4().ToString() ?? string.Empty;
            var (record, errorCode) = session.CreateDownloadRequest(
                request.RequestId,
                request.RequesterDeviceId,
                request.RequesterDeviceName.Trim(),
                request.FileId,
                remote,
                DateTimeOffset.UtcNow,
                TimeSpan.FromSeconds(60));
            if (record is null)
            {
                return errorCode switch
                {
                    "DUPLICATE_REQUEST" => JsonError(409, "DUPLICATE_REQUEST", "该下载申请已处理"),
                    "FILE_NOT_FOUND" => JsonError(404, "FILE_NOT_FOUND", "文件不可用，请确认原文件仍存在"),
                    "SERVICE_UNAVAILABLE" => JsonError(503, "SERVICE_UNAVAILABLE", "待处理申请过多，请稍后重试"),
                    _ => JsonError(400, "INVALID_REQUEST", "下载申请内容无效")
                };
            }
            return Results.Ok(new { requestId = record.RequestId, status = "pending", expiresAt = record.ExpiresAt });
        });

        app.MapGet("/api/v1/download-requests/{requestId}", (string requestId, HttpContext context) =>
        {
            if (!IsValidRequestId(requestId)) return JsonError(404, "REQUEST_NOT_FOUND", "下载申请不存在或已失效");
            var remote = context.Connection.RemoteIpAddress?.MapToIPv4().ToString() ?? string.Empty;
            var record = session.GetDownloadRequest(requestId, remote, DateTimeOffset.UtcNow);
            if (record is null) return JsonError(404, "REQUEST_NOT_FOUND", "下载申请不存在或已失效");
            var approved = record.Status == "approved";
            return Results.Ok(new
            {
                requestId = record.RequestId,
                status = record.Status,
                expiresAt = approved ? record.TokenExpiresAt ?? record.ExpiresAt : record.ExpiresAt,
                inviteToken = approved ? record.InviteToken : null,
                tokenExpiresAt = approved ? record.TokenExpiresAt : null
            });
        });

        app.MapGet("/api/v1/files/{fileId:guid}/content", (Guid fileId, HttpContext context) =>
            ServeFileAsync(context, fileId, publicEndpoint: false));

        app.MapGet("/api/v1/public/files/{fileId:guid}/content", (Guid fileId, HttpContext context) =>
            ServeFileAsync(context, fileId, publicEndpoint: true));

        app.MapPost("/api/v1/public/files", () =>
            JsonError(410, "BROWSER_UPLOAD_DEPRECATED", "该方式已停用，请刷新页面后使用浏览器在线共享"));

        app.MapPost("/api/v1/offers", async (HttpContext context) =>
        {
            var request = await JsonSerializer.DeserializeAsync<OfferRequest>(context.Request.Body,
                new JsonSerializerOptions(JsonSerializerDefaults.Web), context.RequestAborted);
            if (request is null || request.FileId == Guid.Empty || string.IsNullOrWhiteSpace(request.FileName) ||
                !InviteCrypto.IsValidToken(request.InviteToken))
            {
                return Results.BadRequest(new { error = new { code = "INVALID_REQUEST", message = "邀请内容无效" } });
            }
            var offer = new ReceiveOffer(request.OfferId, request.SourceDeviceId, request.SourceDeviceName,
                request.FileId, request.FileName, request.FileSize, request.ExpiresAt,
                context.Connection.RemoteIpAddress?.ToString(), request.SourceHttpPort, request.InviteToken);
            session.ReceiveOffer(offer);
            return Results.Ok(new { offerId = request.OfferId, status = "accepted" });
        });

        app.MapGet("/web", (HttpContext context) => ServeWebAsync(context, null));
        app.MapGet("/web/{**path}", async (string? path, HttpContext context) => await ServeWebAsync(context, path));

        await app.StartAsync(cancellationToken);
    }

    private static IResult JsonError(int status, string code, string message) =>
        Results.Json(new { error = new { code, message } }, statusCode: status);

    private sealed record PeerFile(string FileId, string Name, long? Size, DateTimeOffset? ModifiedAt);
    private sealed record PeerFileEnvelope(PeerFile[]? Files);

    /// <summary>
    /// Browser-facing aggregated public channel: local public files (published + browser uploads)
    /// plus the public lists of every online nearby device, fetched live with a short timeout.
    /// Mirrors the desktop app's public-channel tab so the web page is not limited to local files.
    /// The app-to-app endpoint `/api/v1/public/files` stays device-local.
    /// </summary>
    private async Task<IResult> HandleWebFilesAsync(HttpContext context)
    {
        var items = new List<object>();
        foreach (var file in session.PublishedFiles.Where(file => file.Visibility == FileVisibility.Public))
        {
            items.Add(new
            {
                fileId = file.FileId.ToString(), name = file.Name, size = file.Size, modifiedAt = file.ModifiedAt,
                deviceId = deviceId.ToString(), deviceName, platform = "windows", local = true,
                downloadUrl = $"/api/v1/public/files/{file.FileId}/content", onlineSource = false
            });
        }
        foreach (var relay in relayHub.Files)
        {
            items.Add(new
            {
                fileId = relay.FileId.ToString(), name = relay.Name, size = relay.Size, modifiedAt = relay.ModifiedAt,
                deviceId = deviceId.ToString(), deviceName, platform = "windows", local = true,
                downloadUrl = $"/api/v1/public/files/{relay.FileId}/content", onlineSource = true
            });
        }

        var devices = session.Devices.OrderBy(device => device.Name, StringComparer.CurrentCultureIgnoreCase).ToArray();
        var tasks = devices.Select(async device =>
        {
            try
            {
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(context.RequestAborted);
                timeout.CancelAfter(2500);
                var url = $"http://{device.Address}:{device.HttpPort}/api/v1/public/files";
                var envelope = await WebPeerClient.GetFromJsonAsync<PeerFileEnvelope>(url, timeout.Token);
                return (device, files: envelope?.Files ?? []);
            }
            catch (Exception exception) when (exception is HttpRequestException or TaskCanceledException or JsonException or NotSupportedException or OperationCanceledException)
            {
                return (device, files: Array.Empty<PeerFile>());
            }
        }).ToArray();
        var results = await Task.WhenAll(tasks);
        foreach (var (device, files) in results)
        {
            foreach (var file in files)
            {
                if (string.IsNullOrWhiteSpace(file.FileId) || string.IsNullOrWhiteSpace(file.Name)) continue;
                var platform = device.Platform == DevicePlatform.Windows ? "windows" : "android";
                items.Add(new
                {
                    fileId = file.FileId, name = file.Name, size = file.Size, modifiedAt = file.ModifiedAt,
                    deviceId = device.DeviceId.ToString(), deviceName = device.Name, platform, local = false,
                    downloadUrl = $"http://{device.Address}:{device.HttpPort}/api/v1/public/files/{Uri.EscapeDataString(file.FileId)}/content"
                });
            }
        }
        return Results.Ok(new { files = items });
    }

    private sealed record FileItem(Guid FileId, string Name, long? Size, DateTimeOffset? ModifiedAt, string Visibility);

    private static bool IsValidRequestId(string? value) =>
        !string.IsNullOrWhiteSpace(value) && value.Length <= 128 && value.All(ch => !char.IsWhiteSpace(ch) && ch >= 0x20);

    private static IResult FileListResult(IEnumerable<FileItem> files) => Results.Ok(new
    {
        files = files.Select(file => new
        {
            fileId = file.FileId,
            name = file.Name,
            size = file.Size,
            modifiedAt = file.ModifiedAt,
            visibility = file.Visibility
        })
    });

    private async Task<IResult> ServeRelayAsync(HttpContext context, Guid fileId)
    {
        BrowserRelayHub.ContentStream relay;
        try
        {
            relay = await relayHub.OpenStreamAsync(fileId, context.RequestAborted);
        }
        catch (RelayException exception)
        {
            return JsonError(exception.StatusCode, exception.Code, exception.Message);
        }
        await using (relay)
        {
            context.Response.ContentType = "application/octet-stream";
            context.Response.ContentLength = relay.ContentLength;
            context.Response.Headers.ContentEncoding = "identity";
            context.Response.Headers.CacheControl = "no-store";
            context.Response.Headers.ContentDisposition = BuildContentDisposition(relay.FileName);
            try
            {
                await relay.CopyToAsync(context.Response.Body, 1024 * 1024, context.RequestAborted);
            }
            catch (OperationCanceledException)
            {
                return Results.Empty;
            }
        }
        return Results.Empty;
    }

    private async Task<IResult> ServeFileAsync(HttpContext context, Guid fileId, bool publicEndpoint)
    {
        string sourcePath;
        string fileName;
        string? encryptionToken = null;
        var plainText = !publicEndpoint && string.Equals(context.Request.Query["plain"].FirstOrDefault(), "1", StringComparison.Ordinal);
        if (publicEndpoint)
        {
            var file = session.FindFile(fileId);
            if (file is not null && file.Visibility == FileVisibility.Public)
            {
                sourcePath = file.SourceReference;
                fileName = file.Name;
            }
            else
            {
                return await ServeRelayAsync(context, fileId);
            }
        }
        else
        {
            var inviteToken = context.Request.Headers["X-Qingzhou-Invite"].FirstOrDefault();
            if (string.IsNullOrEmpty(inviteToken)) inviteToken = context.Request.Query["invite"].FirstOrDefault();
            if (!string.IsNullOrEmpty(inviteToken))
            {
                // Invitation download: only the invited device (token + matching fileId + source
                // address, before expiry) may read it, and the payload is AES-CTR encrypted.
                var remote = context.Connection.RemoteIpAddress?.MapToIPv4().ToString() ?? string.Empty;
                if (!InviteCrypto.IsValidToken(inviteToken) ||
                    !session.TryValidateInvite(inviteToken, fileId, remote, DateTimeOffset.UtcNow))
                {
                    return JsonError(403, "INVITE_INVALID", "邀请无效或已过期");
                }
                var file = session.FindFile(fileId);
                if (file is null)
                {
                    return JsonError(404, "FILE_NOT_FOUND", "文件不可用，请确认原文件仍存在");
                }
                sourcePath = file.SourceReference;
                fileName = file.Name;
                // Browser downloads cannot decrypt the app-to-app AES-CTR stream; with a valid invite
                // token a browser may request plaintext (?plain=1) while app clients keep encryption.
                encryptionToken = plainText ? null : inviteToken;
            }
            else
            {
                // Non-public endpoint without an invitation only serves public files (device-detail
                // downloads). Private files are never listed here and require an invitation.
                var file = session.FindFile(fileId);
                if (file is null)
                {
                    return JsonError(404, "FILE_NOT_FOUND", "文件不可用，请确认原文件仍存在");
                }
                if (file.Visibility != FileVisibility.Public)
                {
                    return JsonError(403, "INVITE_INVALID", "邀请无效或已过期");
                }
                sourcePath = file.SourceReference;
                fileName = file.Name;
            }
        }

        if (!File.Exists(sourcePath))
        {
            return JsonError(404, "FILE_NOT_FOUND", "文件不可用，请确认原文件仍存在");
        }

        FileStream stream;
        try
        {
            stream = new FileStream(sourcePath, FileMode.Open, FileAccess.Read, FileShare.Read,
                1024 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
        }
        catch (Exception exception) when (exception is IOException or UnauthorizedAccessException)
        {
            return JsonError(500, "SOURCE_UNREADABLE", "文件不可用，请确认原文件仍存在");
        }

        context.Response.ContentType = "application/octet-stream";
        context.Response.ContentLength = stream.Length;
        context.Response.Headers.ContentEncoding = "identity";
        context.Response.Headers.CacheControl = "no-store";
        if (publicEndpoint || plainText)
        {
            context.Response.Headers.ContentDisposition = BuildContentDisposition(fileName);
        }
        if (encryptionToken is not null)
        {
            await using var encrypted = InviteCrypto.CreateEncryptingStream(stream, encryptionToken, fileId);
            await encrypted.CopyToAsync(context.Response.Body, 1024 * 1024, context.RequestAborted);
        }
        else
        {
            // Plaintext local files can use the platform send-file path (TransmitFile on Windows),
            // avoiding managed read/write copies on the hot path.
            var bodyFeature = context.Features.Get<IHttpResponseBodyFeature>();
            if (bodyFeature is not null)
            {
                var length = stream.Length;
                await stream.DisposeAsync();
                await bodyFeature.SendFileAsync(sourcePath, 0, length, context.RequestAborted);
                return Results.Empty;
            }
            await using (stream)
            {
                await stream.CopyToAsync(context.Response.Body, 1024 * 1024, context.RequestAborted);
            }
        }
        return Results.Empty;
    }

    private static string BuildContentDisposition(string fileName)
    {
        var fallback = new string(fileName.Select(ch =>
            ch is >= (char)0x20 and <= (char)0x7E && ch != '"' && ch != '\\' && ch != ';' && ch != '%' ? ch : '_').ToArray());
        if (string.IsNullOrWhiteSpace(fallback)) fallback = "file";
        var encoded = Uri.EscapeDataString(fileName);
        return $"attachment; filename=\"{fallback}\"; filename*=UTF-8''{encoded}";
    }

    private static readonly Dictionary<string, string> WebResources = new(StringComparer.OrdinalIgnoreCase)
    {
        ["index.html"] = "web/index.html",
        ["assets/app.css"] = "web/assets/app.css",
        ["assets/app.js"] = "web/assets/app.js",
        ["assets/browser-source.js"] = "web/assets/browser-source.js",
        ["assets/logo.svg"] = "web/assets/logo.svg",
        ["assets/apple-touch-icon.png"] = "web/assets/apple-touch-icon.png"
    };

    private async Task ServeWebAsync(HttpContext context, string? path)
    {
        var relative = (path ?? string.Empty).Replace('\\', '/').Trim('/');
        if (relative.Length == 0) relative = "index.html";
        if (relative.Contains("..", StringComparison.Ordinal) || !WebResources.TryGetValue(relative, out var resourceName))
        {
            await WriteWebNotFoundAsync(context);
            return;
        }
        await using var resource = typeof(LocalHttpHost).Assembly.GetManifestResourceStream(resourceName);
        if (resource is null)
        {
            await WriteWebNotFoundAsync(context);
            return;
        }
        using var buffer = new MemoryStream();
        await resource.CopyToAsync(buffer, context.RequestAborted);
        context.Response.StatusCode = 200;
        context.Response.ContentType = WebContentType(relative);
        context.Response.Headers.CacheControl = "no-store";
        context.Response.Headers["X-Content-Type-Options"] = "nosniff";
        await context.Response.Body.WriteAsync(buffer.ToArray(), context.RequestAborted);
    }

    private static async Task WriteWebNotFoundAsync(HttpContext context)
    {
        context.Response.StatusCode = 404;
        context.Response.ContentType = "text/plain; charset=utf-8";
        await context.Response.WriteAsync("Not Found", context.RequestAborted);
    }

    private static string WebContentType(string path) => Path.GetExtension(path).ToLowerInvariant() switch
    {
        ".html" => "text/html; charset=utf-8",
        ".css" => "text/css; charset=utf-8",
        ".js" => "text/javascript; charset=utf-8",
        ".svg" => "image/svg+xml",
        ".png" => "image/png",
        ".ico" => "image/x-icon",
        ".json" => "application/json; charset=utf-8",
        _ => "application/octet-stream"
    };

    public async ValueTask DisposeAsync()
    {
        await relayHub.CloseAllAsync();
        if (app is not null) await app.StopAsync();
        if (app is not null) await app.DisposeAsync();
    }

    private sealed record OfferRequest(Guid OfferId, Guid SourceDeviceId, string SourceDeviceName,
        Guid FileId, string FileName, long? FileSize, DateTimeOffset ExpiresAt, int? SourceHttpPort,
        string? InviteToken);

    private sealed record DownloadRequestRequest(string RequestId, string RequesterDeviceId,
        string RequesterDeviceName, Guid FileId);
}
