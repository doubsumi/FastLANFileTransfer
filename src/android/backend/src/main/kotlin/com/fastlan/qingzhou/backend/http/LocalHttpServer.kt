package com.fastlan.qingzhou.backend.http

import com.fastlan.qingzhou.backend.model.DiagnosticSink
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.SharedFileInfo
import com.fastlan.qingzhou.backend.net.LanAddresses
import com.fastlan.qingzhou.backend.net.RemoteAccessPolicy
import com.fastlan.qingzhou.backend.protocol.ApiException
import com.fastlan.qingzhou.backend.protocol.DeviceInfoDto
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.protocol.FileListDto
import com.fastlan.qingzhou.backend.protocol.IsoTime
import com.fastlan.qingzhou.backend.protocol.OfferAcceptedDto
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.protocol.ProtocolJson
import com.fastlan.qingzhou.backend.protocol.PublishedFileDto
import com.fastlan.qingzhou.backend.protocol.PublishedFileEnvelopeDto
import com.fastlan.qingzhou.backend.protocol.WebPublicFileDto
import com.fastlan.qingzhou.backend.protocol.WebPublicFileListDto
import com.fastlan.qingzhou.backend.session.QingzhouEngine
import com.fastlan.qingzhou.backend.session.PreparedUpload
import com.fastlan.qingzhou.backend.session.RemoteFilesOutcome
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Ktor Server CIO implementation of the `/api/v1` endpoints plus the shared browser page.
 *
 * Listens on the IPv4 wildcard address (all LAN interfaces) on a sticky port, with source
 * addresses checked against [accessPolicy] before anything else. API errors use the protocol
 * error envelope and never include paths, stack traces or internal details. File contents are
 * written straight from the source stream into the response body through one reusable buffer.
 */
internal class LocalHttpServer(
    private val backend: QingzhouEngine,
    private val accessPolicy: RemoteAccessPolicy,
    private val bindHost: String,
    private val port: Int = 0,
    private val diagnostics: DiagnosticSink = DiagnosticSink.NONE
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private val rateLimiter = RateLimiter()

    var boundPort: Int = -1
        private set

    suspend fun start() {
        val srv = embeddedServer(CIO, port = port, host = bindHost) {
            installRoutes()
        }
        srv.start(wait = false)
        val connectors = srv.engine.resolvedConnectors()
        boundPort = connectors.firstOrNull()?.port
            ?: throw IllegalStateException("HTTP server has no resolved connector")
        server = srv
    }

    suspend fun stop() {
        val current = server
        server = null
        if (current != null) {
            current.stop(gracePeriodMillis = 0, timeoutMillis = 1_500)
        }
    }

    private fun Application.installRoutes() {
        routing {
            route(Protocol.API_PREFIX) {
                get("/device") {
                    call.apiCall {
                        requireOnline()
                        val json = ProtocolJson.json.encodeToString(DeviceInfoDto.serializer(), backend.deviceInfoDto())
                        respondJson(json)
                    }
                }
                get("/files") {
                    call.apiCall {
                        requireOnline()
                        // Public device-detail listing only: non-public files never appear here and
                        // are only exposed to an invited receiver through the offer flow.
                        respondJson(encodeFileList(backend.publishedFiles.value.filter { it.visibility == FileVisibility.PUBLIC }))
                    }
                }
                get("/public/files") {
                    call.apiCall {
                        requireOnline()
                        // Read-only public listing is fetched cross-origin by the browser page on
                        // another device of the same LAN (LAN-wide public channel aggregation).
                        call.response.header("Access-Control-Allow-Origin", "*")
                        respondJson(encodeFileList(backend.publicChannelFiles()))
                    }
                }
                get("/web/files") {
                    call.apiCall {
                        requireOnline()
                        respondJson(encodeWebFileList())
                    }
                }
                get("/files/{fileId}/content") {
                    handleContentRequest(call, publicOnly = false)
                }
                get("/public/files/{fileId}/content") {
                    handleContentRequest(call, publicOnly = true)
                }
                post("/public/files") {
                    call.apiCall {
                        requireOnline()
                        val mediaType = request.contentType().withoutParameters()
                        if (mediaType != ContentType.Application.OctetStream) {
                            throw ApiException(ErrorCode.UNSUPPORTED_MEDIA, "仅支持以原始文件流上传")
                        }
                        val rawNameHeader = request.headers[Protocol.HEADER_FILE_NAME]
                            ?: throw ApiException(ErrorCode.INVALID_REQUEST, "缺少文件名")
                        if (rawNameHeader.isEmpty() || rawNameHeader.length > Protocol.MAX_UPLOAD_HEADER_CHARS) {
                            throw ApiException(ErrorCode.INVALID_REQUEST, "文件名无效")
                        }
                        val fileName = decodeUploadFileName(rawNameHeader)
                            ?: throw ApiException(ErrorCode.INVALID_REQUEST, "文件名无效")
                        val declaredLength = request.headers[HttpHeaders.ContentLength]?.let { raw ->
                            raw.toLongOrNull() ?: throw ApiException(ErrorCode.INVALID_REQUEST, "请求内容无效")
                        }
                        if (declaredLength != null && declaredLength < 0) {
                            throw ApiException(ErrorCode.INVALID_REQUEST, "请求内容无效")
                        }
                        val channel = receiveChannel()
                        val saved = backend.acceptBrowserUpload(fileName, declaredLength) { buffer ->
                            channel.readAvailable(buffer, 0, buffer.size)
                        }
                        val dto = PublishedFileDto(
                            fileId = saved.fileId,
                            name = saved.name,
                            size = saved.sizeBytes,
                            modifiedAt = saved.modifiedAtEpochMillis?.let(IsoTime::format)
                        )
                        val json = ProtocolJson.json.encodeToString(
                            PublishedFileEnvelopeDto.serializer(),
                            PublishedFileEnvelopeDto(dto)
                        )
                        respondJson(json, HttpStatusCode.Created)
                    }
                }
                post("/offers") {
                    call.apiCall {
                        requireOnline()
                        val type = request.contentType()
                        if (type.withoutParameters() != ContentType.Application.Json) {
                            throw ApiException(ErrorCode.UNSUPPORTED_MEDIA)
                        }
                        val text = readBodyLimited(Protocol.MAX_OFFER_BODY_BYTES)
                        val dto = ProtocolJson.decodeOfferRequest(text)
                            ?: throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
                        val declaredVersion = ProtocolJson.readOptionalProtocolVersion(text)
                        if (declaredVersion != null && declaredVersion != Protocol.VERSION) {
                            throw ApiException(ErrorCode.UNSUPPORTED_PROTOCOL)
                        }
                        val remote = remoteInet4 ?: throw ApiException(ErrorCode.LAN_ACCESS_DENIED)
                        val accepted = backend.registerIncomingOffer(dto, remote.hostAddress ?: "")
                        val json = ProtocolJson.json.encodeToString(OfferAcceptedDto.serializer(), accepted)
                        respondJson(json)
                    }
                }
                route("{...}") {
                    handle {
                        call.apiCall { throw notFound() }
                    }
                }
            }
            route("/web") {
                get {
                    call.serveWebResource("index.html")
                }
                get("/{path...}") {
                    val segments = call.parameters.getAll("path").orEmpty()
                    val relative = if (segments.isEmpty()) "index.html" else segments.joinToString("/")
                    call.serveWebResource(relative)
                }
            }
            route("{...}") {
                handle {
                    call.apiCall { throw notFound() }
                }
            }
        }
    }

    /**
     * Browser-facing aggregated public channel: this device's public files (published + browser
     * uploads) plus the public lists of every online nearby device, fetched live with a short
     * timeout. Mirrors what the desktop/mobile apps show in their public-channel tab so the web
     * page is not limited to the host's own files. Existing `/api/v1/public/files` stays
     * device-local for the app-to-app protocol.
     */
    private suspend fun encodeWebFileList(): String {
        val localDevice = backend.localDevice
        val items = ArrayList<WebPublicFileDto>()
        backend.publicChannelFiles().forEach { file ->
            items += WebPublicFileDto(
                fileId = file.fileId,
                name = file.name,
                size = file.sizeBytes,
                modifiedAt = file.modifiedAtEpochMillis?.let(IsoTime::format),
                deviceId = localDevice.deviceId,
                deviceName = localDevice.deviceName,
                platform = localDevice.platform.wire,
                local = true,
                downloadUrl = "${Protocol.API_PREFIX}/public/files/${file.fileId}/content"
            )
        }
        val peers = backend.nearbyDevices.value.sortedWith(
            compareBy({ it.deviceName.lowercase() }, { it.deviceId })
        )
        val remote = coroutineScope {
            peers.map { device ->
                async {
                    val outcome = withTimeoutOrNull(2_500L) {
                        runCatching { backend.listRemotePublicFiles(device.deviceId) }.getOrNull()
                    }
                    device to ((outcome as? RemoteFilesOutcome.Success)?.files.orEmpty())
                }
            }.awaitAll()
        }
        remote.forEach { (device, files) ->
            files.forEach { file ->
                items += WebPublicFileDto(
                    fileId = file.fileId,
                    name = file.name,
                    size = file.sizeBytes,
                    modifiedAt = file.modifiedAtEpochMillis?.let(IsoTime::format),
                    deviceId = device.deviceId,
                    deviceName = device.deviceName,
                    platform = device.platform.wire,
                    local = false,
                    downloadUrl = "http://${device.hostAddress}:${device.httpPort}" +
                        "${Protocol.API_PREFIX}/public/files/${file.fileId}/content"
                )
            }
        }
        return ProtocolJson.json.encodeToString(WebPublicFileListDto.serializer(), WebPublicFileListDto(items))
    }

    private fun encodeFileList(files: List<SharedFileInfo>): String {
        val dtos = files.map { info ->
            PublishedFileDto(
                fileId = info.fileId,
                name = info.name,
                size = info.sizeBytes,
                modifiedAt = info.modifiedAtEpochMillis?.let(IsoTime::format)
            )
        }
        return ProtocolJson.json.encodeToString(FileListDto.serializer(), FileListDto(dtos))
    }

    private suspend fun handleContentRequest(call: ApplicationCall, publicOnly: Boolean) {
        if (publicOnly) {
            // Allow the browser page opened on another LAN device to read errors and probe the
            // remote public content endpoint before starting the native download.
            call.response.header("Access-Control-Allow-Origin", "*")
        }
        val remote = call.remoteInet4
        if (remote == null || !accessPolicy.isAllowed(remote)) {
            call.respondApiError(ApiException(ErrorCode.LAN_ACCESS_DENIED))
            return
        }
        if (!rateLimiter.allow(remote.hostAddress ?: "")) {
            call.response.header("Retry-After", "1")
            call.respondApiError(ApiException(ErrorCode.RATE_LIMITED))
            return
        }
        val fileId = call.parameters["fileId"].orEmpty()
        val inviteToken = if (publicOnly) null else call.request.headers[Protocol.HEADER_INVITE]
        val upload: PreparedUpload = try {
            backend.prepareUpload(fileId, remote.hostAddress ?: "", publicOnly = publicOnly, inviteToken = inviteToken)
        } catch (e: ApiException) {
            call.respondApiError(e)
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics.log("prepare upload failed: ${e.javaClass.simpleName}")
            call.respondApiError(ApiException(ErrorCode.INTERNAL_ERROR))
            return
        }

        call.response.header(HttpHeaders.ContentEncoding, "identity")
        call.response.header(HttpHeaders.CacheControl, "no-store")
        if (publicOnly) {
            call.response.header(HttpHeaders.ContentDisposition, contentDisposition(upload.fileName))
        }
        try {
            call.respondBytesWriter(
                contentType = ContentType.Application.OctetStream,
                status = HttpStatusCode.OK,
                contentLength = upload.contentLength
            ) {
                try {
                    backend.pumpUpload(upload) { buffer, offset, length ->
                        writeFully(buffer, offset, length)
                    }
                    flush()
                } catch (e: CancellationException) {
                    // Fail the body channel so Ktor CIO closes the TCP connection immediately
                    // instead of leaving the peer waiting for the remaining declared bytes.
                    cancel(java.io.IOException("upload cancelled", e))
                    throw e
                } catch (e: Throwable) {
                    diagnostics.log("content response aborted: ${e.javaClass.simpleName}: ${e.message}")
                    cancel(java.io.IOException("upload aborted", e))
                    throw e
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // The body channel was already failed above; rethrowing lets Ktor tear the call down.
            throw e
        }
    }

    private fun decodeUploadFileName(headerValue: String): String? {
        val decoded = try {
            // Percent-encoded UTF-8 (encodeURIComponent on the page). Keep literal '+' intact.
            URLDecoder.decode(headerValue.replace("+", "%2B"), Charsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            return null
        }
        val trimmed = decoded.trim()
        if (trimmed.isEmpty() || trimmed.length > Protocol.MAX_UPLOAD_HEADER_CHARS) return null
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
        return trimmed
    }

    private fun contentDisposition(fileName: String): String {
        val fallback = buildString {
            for (ch in fileName) {
                append(if (ch.code in 0x20..0x7E && ch != '"' && ch != '\\' && ch != ';' && ch != '%') ch else '_')
            }
        }.ifBlank { "file" }
        val encoded = URLEncoder.encode(fileName, Charsets.UTF_8.name()).replace("+", "%20")
        return "attachment; filename=\"$fallback\"; filename*=UTF-8''$encoded"
    }

    private suspend fun ApplicationCall.serveWebResource(relativePath: String) {
        val remote = remoteInet4
        if (remote == null || !accessPolicy.isAllowed(remote)) {
            respondText("仅允许同一局域网设备访问", plainText(), HttpStatusCode.Forbidden)
            return
        }
        if (!rateLimiter.allow(remote.hostAddress ?: "")) {
            response.header("Retry-After", "1")
            respondText("请求过于频繁，请稍后重试", plainText(), HttpStatusCode.TooManyRequests)
            return
        }
        if (!backend.isOnline()) {
            respondText("设备当前不在线", plainText(), HttpStatusCode.ServiceUnavailable)
            return
        }
        val normalized = relativePath.trimStart('/').ifEmpty { "index.html" }
        val segments = normalized.split('/')
        if (normalized.contains('\\') || normalized.contains("..") || segments.any { it.isEmpty() }) {
            respondText("Not Found", plainText(), HttpStatusCode.NotFound)
            return
        }
        val bytes = readWebResource(normalized)
        if (bytes == null) {
            respondText("Not Found", plainText(), HttpStatusCode.NotFound)
            return
        }
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header("X-Content-Type-Options", "nosniff")
        respondBytes(bytes, webContentType(normalized), HttpStatusCode.OK)
    }

    private fun plainText(): ContentType = ContentType.Text.Plain.withParameter("charset", "utf-8")

    private fun webContentType(path: String): ContentType = when (path.substringAfterLast('.', "").lowercase()) {
        "html" -> ContentType.Text.Html.withParameter("charset", "utf-8")
        "css" -> ContentType.Text.CSS.withParameter("charset", "utf-8")
        "js" -> ContentType.Text.JavaScript.withParameter("charset", "utf-8")
        "svg" -> ContentType.Image.SVG
        "png" -> ContentType.Image.PNG
        "ico" -> ContentType("image", "x-icon")
        "json" -> ContentType.Application.Json.withParameter("charset", "utf-8")
        else -> ContentType.Application.OctetStream
    }

    private fun readWebResource(relativePath: String): ByteArray? {
        val stream = LocalHttpServer::class.java.classLoader?.getResourceAsStream("web/$relativePath") ?: return null
        return stream.use { it.readBytes() }
    }

    private val ApplicationCall.remoteInet4: java.net.Inet4Address?
        get() {
            val raw = try {
                request.origin.remoteAddress
            } catch (_: Exception) {
                return null
            }
            return LanAddresses.toInet4(LanAddresses.parseLiteral(raw) ?: return null)
        }

    private suspend fun ApplicationCall.apiCall(block: suspend ApplicationCall.() -> Unit) {
        try {
            val remote = remoteInet4
            if (remote == null || !accessPolicy.isAllowed(remote)) {
                throw ApiException(ErrorCode.LAN_ACCESS_DENIED)
            }
            if (!rateLimiter.allow(remote.hostAddress ?: "")) {
                response.header("Retry-After", "1")
                throw ApiException(ErrorCode.RATE_LIMITED)
            }
            block()
        } catch (e: ApiException) {
            respondApiError(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics.log("http handler failed: ${e.javaClass.simpleName}: ${e.message}")
            respondApiError(ApiException(ErrorCode.INTERNAL_ERROR))
        }
    }

    private suspend fun ApplicationCall.requireOnline() {
        if (!backend.isOnline()) {
            throw if (backend.status.value.state == ServiceState.OFFLINE) {
                ApiException(ErrorCode.DEVICE_OFFLINE)
            } else {
                ApiException(ErrorCode.SERVICE_UNAVAILABLE)
            }
        }
    }

    private fun notFound(): ApiException = ApiException(ErrorCode.FILE_NOT_FOUND, "请求的资源不存在")

    private suspend fun ApplicationCall.respondJson(json: String, status: HttpStatusCode = HttpStatusCode.OK) {
        respondText(json, ContentType.parse(Protocol.HEADER_JSON), status)
    }

    private suspend fun ApplicationCall.respondApiError(error: ApiException) {
        val json = ProtocolJson.encodeError(error.errorCode, error.userMessage)
        respondJson(json, HttpStatusCode.fromValue(error.errorCode.httpStatus))
    }

    private suspend fun ApplicationCall.readBodyLimited(maxBytes: Int): String {
        val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > maxBytes) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "请求内容过大")
        }
        val channel = receiveChannel()
        val out = ByteArrayOutputStream(minOf(maxBytes, 1024))
        val buffer = ByteArray(2048)
        var total = 0
        while (true) {
            val read = channel.readAvailable(buffer, 0, buffer.size)
            if (read == -1) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) throw ApiException(ErrorCode.INVALID_REQUEST, "请求内容过大")
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
