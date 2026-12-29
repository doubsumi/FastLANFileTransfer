using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Json;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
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
    private readonly WindowsPublicUploadStore publicUploadStore;
    private static readonly HttpClient WebPeerClient = new() { Timeout = TimeSpan.FromSeconds(2.5) };
    private readonly PeerRateLimiter rateLimiter = new();
    private WebApplication? app;
    public int Port { get; }

    public LocalHttpHost(int port, SessionState session, Guid deviceId, string deviceName,
        IFileStore? fileStore = null, WindowsPublicUploadStore? publicUploadStore = null)
    {
        Port = port;
        this.session = session;
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.fileStore = fileStore ?? new WindowsFileStore();
        this.publicUploadStore = publicUploadStore ?? new WindowsPublicUploadStore();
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

        app.Use(async (context, next) =>
        {
            if (HttpMethods.IsGet(context.Request.Method) &&
                (context.Request.Path.StartsWithSegments("/api/v1/public") ||
                 context.Request.Path.StartsWithSegments("/api/v1/device")))
            {
                context.Response.Headers.AccessControlAllowOrigin = "*";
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
                .Where(file => file.Visibility == FileVisibility.Public)
                .Select(file => new FileItem(file.FileId, file.Name, file.Size, file.ModifiedAt))));

        app.MapGet("/api/v1/public/files", () =>
        {
            var files = session.PublishedFiles
                .Where(file => file.Visibility == FileVisibility.Public)
                .Select(file => new FileItem(file.FileId, file.Name, file.Size, file.ModifiedAt))
                .Concat(session.PublicUploads.Select(file => new FileItem(file.FileId, file.Name, file.Size, file.ModifiedAt)));
            return FileListResult(files);
        });

        app.MapGet("/api/v1/web/files", (Delegate)HandleWebFilesAsync);

        app.MapGet("/api/v1/files/{fileId:guid}/content", (Guid fileId, HttpContext context) =>
            ServeFileAsync(context, fileId, publicEndpoint: false));

        app.MapGet("/api/v1/public/files/{fileId:guid}/content", (Guid fileId, HttpContext context) =>
            ServeFileAsync(context, fileId, publicEndpoint: true));

        Func<HttpContext, Task<IResult>> uploadHandler = HandlePublicUploadAsync;
        app.MapPost("/api/v1/public/files", (Delegate)uploadHandler);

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

    private static bool TryDecodeUploadName(string raw, out string decoded)
    {
        decoded = string.Empty;
        for (var i = 0; i < raw.Length; i++)
        {
            if (raw[i] != '%') continue;
            if (i + 2 >= raw.Length || !Uri.IsHexDigit(raw[i + 1]) || !Uri.IsHexDigit(raw[i + 2])) return false;
            i += 2;
        }
        try
        {
            decoded = Uri.UnescapeDataString(raw).Trim();
            return true;
        }
        catch (UriFormatException)
        {
            return false;
        }
    }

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
                downloadUrl = $"/api/v1/public/files/{file.FileId}/content"
            });
        }
        foreach (var upload in session.PublicUploads)
        {
            items.Add(new
            {
                fileId = upload.FileId.ToString(), name = upload.Name, size = upload.Size, modifiedAt = upload.ModifiedAt,
                deviceId = deviceId.ToString(), deviceName, platform = "windows", local = true,
                downloadUrl = $"/api/v1/public/files/{upload.FileId}/content"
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

    private async Task<IResult> HandlePublicUploadAsync(HttpContext context)
    {
        var mediaType = context.Request.ContentType?.Split(';')[0].Trim();
        if (!string.Equals(mediaType, "application/octet-stream", StringComparison.OrdinalIgnoreCase))
        {
            return JsonError(415, "UNSUPPORTED_MEDIA", "仅支持以原始文件流上传");
        }
        var rawName = context.Request.Headers["X-File-Name"].ToString();
        if (string.IsNullOrWhiteSpace(rawName) || rawName.Length > 1024)
        {
            return JsonError(400, "INVALID_REQUEST", "文件名无效");
        }
        if (!TryDecodeUploadName(rawName, out var decodedName))
        {
            return JsonError(400, "INVALID_REQUEST", "文件名无效");
        }
        if (decodedName.Length == 0 || decodedName.Length > 1024 || decodedName.Any(ch => ch < 0x20 || ch == 0x7F))
        {
            return JsonError(400, "INVALID_REQUEST", "文件名无效");
        }
        long? declaredLength = null;
        if (context.Request.ContentLength is long length)
        {
            if (length < 0) return JsonError(400, "INVALID_REQUEST", "请求内容无效");
            declaredLength = length;
        }

        var safeName = WindowsFileStore.SanitizeName(decodedName);
        string partPath;
        try
        {
            partPath = publicUploadStore.CreatePartPath();
        }
        catch (Exception exception) when (exception is IOException or UnauthorizedAccessException)
        {
            return JsonError(507, "DESTINATION_UNAVAILABLE", "无法保存文件，请检查存储空间");
        }

        var committed = false;
        long total = 0;
        try
        {
            await using (var output = new FileStream(partPath, FileMode.Create, FileAccess.Write, FileShare.None,
                256 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                var buffer = new byte[256 * 1024];
                int read;
                while ((read = await context.Request.Body.ReadAsync(buffer, context.RequestAborted)) > 0)
                {
                    total += read;
                    await output.WriteAsync(buffer.AsMemory(0, read), context.RequestAborted);
                }
                await output.FlushAsync(context.RequestAborted);
            }
            if (declaredLength is long expected && total != expected)
            {
                return JsonError(400, "INVALID_REQUEST", "上传中断，文件未保存");
            }
            var finalPath = publicUploadStore.CommitPart(partPath, safeName);
            committed = true;
            var finalName = Path.GetFileName(finalPath);
            var fileId = Guid.NewGuid();
            var modifiedAt = DateTimeOffset.UtcNow;
            session.AddPublicUpload(new PublicUploadFile(fileId, finalName, total, modifiedAt, finalPath));
            return Results.Json(new
            {
                file = new { fileId, name = finalName, size = total, modifiedAt }
            }, statusCode: 201);
        }
        catch (OperationCanceledException)
        {
            return Results.Empty;
        }
        catch (BadHttpRequestException)
        {
            return JsonError(400, "INVALID_REQUEST", "上传中断，文件未保存");
        }
        catch (Exception exception) when (exception is IOException or UnauthorizedAccessException)
        {
            return JsonError(507, "DESTINATION_UNAVAILABLE", "无法保存文件，请检查存储空间");
        }
        finally
        {
            if (!committed)
            {
                publicUploadStore.DeletePart(partPath);
            }
        }
    }

    private sealed record FileItem(Guid FileId, string Name, long? Size, DateTimeOffset? ModifiedAt);

    private static IResult FileListResult(IEnumerable<FileItem> files) => Results.Ok(new
    {
        files = files.Select(file => new
        {
            fileId = file.FileId,
            name = file.Name,
            size = file.Size,
            modifiedAt = file.ModifiedAt
        })
    });

    private async Task<IResult> ServeFileAsync(HttpContext context, Guid fileId, bool publicEndpoint)
    {
        string sourcePath;
        string fileName;
        string? encryptionToken = null;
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
                var upload = session.FindPublicUpload(fileId);
                if (upload is null)
                {
                    return JsonError(404, "FILE_NOT_FOUND", "文件不可用，请确认原文件仍存在");
                }
                sourcePath = upload.StoragePath;
                fileName = upload.Name;
            }
        }
        else
        {
            var inviteToken = context.Request.Headers["X-Qingzhou-Invite"].FirstOrDefault();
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
                encryptionToken = inviteToken;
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
                256 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
        }
        catch (Exception exception) when (exception is IOException or UnauthorizedAccessException)
        {
            return JsonError(500, "SOURCE_UNREADABLE", "文件不可用，请确认原文件仍存在");
        }

        context.Response.ContentType = "application/octet-stream";
        context.Response.ContentLength = stream.Length;
        context.Response.Headers.ContentEncoding = "identity";
        context.Response.Headers.CacheControl = "no-store";
        if (publicEndpoint)
        {
            context.Response.Headers.ContentDisposition = BuildContentDisposition(fileName);
        }
        if (encryptionToken is not null)
        {
            await using var encrypted = InviteCrypto.CreateEncryptingStream(stream, encryptionToken, fileId);
            await encrypted.CopyToAsync(context.Response.Body, 256 * 1024, context.RequestAborted);
        }
        else
        {
            await using (stream)
            {
                await stream.CopyToAsync(context.Response.Body, 256 * 1024, context.RequestAborted);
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
        if (app is not null) await app.StopAsync();
        if (app is not null) await app.DisposeAsync();
    }

    private sealed record OfferRequest(Guid OfferId, Guid SourceDeviceId, string SourceDeviceName,
        Guid FileId, string FileName, long? FileSize, DateTimeOffset ExpiresAt, int? SourceHttpPort,
        string? InviteToken);
}
