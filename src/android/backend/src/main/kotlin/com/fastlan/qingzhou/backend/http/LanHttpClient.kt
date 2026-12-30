package com.fastlan.qingzhou.backend.http

import com.fastlan.qingzhou.backend.model.ContentUnavailableException
import com.fastlan.qingzhou.backend.model.DestinationUnavailableException
import com.fastlan.qingzhou.backend.model.DiagnosticSink
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.RemoteFileInfo
import com.fastlan.qingzhou.backend.protocol.ApiException
import com.fastlan.qingzhou.backend.protocol.DeviceInfoDto
import com.fastlan.qingzhou.backend.protocol.DownloadRequestCreatedDto
import com.fastlan.qingzhou.backend.protocol.DownloadRequestDto
import com.fastlan.qingzhou.backend.protocol.DownloadRequestStatusDto
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.protocol.FileListDto
import com.fastlan.qingzhou.backend.protocol.OfferAcceptedDto
import com.fastlan.qingzhou.backend.protocol.OfferRequestDto
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.protocol.ProtocolJson
import com.fastlan.qingzhou.backend.protocol.UserMessages
import com.fastlan.qingzhou.backend.transfer.FileNamePolicy
import com.fastlan.qingzhou.backend.transfer.InviteCrypto
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.http.withCharset
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.crypto.Cipher

/**
 * Streaming HTTP/1.1 client for peers' `/api/v1` endpoints, built on Ktor Client CIO.
 *
 * File bodies are read straight from the response channel into one reusable buffer and handed to
 * a [DownloadSink]; the body is never materialised as ByteArray/String.
 */
class LanHttpClient(
    private val bufferBytes: Int = Protocol.RECOMMENDED_TRANSFER_BUFFER_BYTES,
    private val connectTimeoutMillis: Long = 5_000L,
    private val socketTimeoutMillis: Long = 60_000L,
    private val jsonTimeoutMillis: Long = 10_000L,
    private val diagnostics: DiagnosticSink = DiagnosticSink.NONE
) : AutoCloseable {
    init {
        require(bufferBytes >= 16 * 1024) { "bufferBytes too small" }
    }

    private val client: HttpClient = HttpClient(CIO) {
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = this@LanHttpClient.connectTimeoutMillis
            socketTimeoutMillis = this@LanHttpClient.socketTimeoutMillis
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        }
    }

    suspend fun fetchDeviceInfo(endpoint: HttpEndpoint): DeviceInfoDto {
        val body = jsonRequest("${endpoint.baseUrl}${Protocol.API_PREFIX}/device") ?: throw unexpectedResponse()
        val dto = try {
            ProtocolJson.json.decodeFromString(DeviceInfoDto.serializer(), body)
        } catch (e: Exception) {
            throw unexpectedResponse(e)
        }
        if (dto.protocolVersion != Protocol.VERSION) {
            throw ApiException(ErrorCode.UNSUPPORTED_PROTOCOL, "对方应用版本不兼容，请更新后重试")
        }
        return dto
    }

    suspend fun listFiles(endpoint: HttpEndpoint, publicOnly: Boolean = false): List<RemoteFileInfo> {
        val path = if (publicOnly) "/public/files" else "/files"
        val body = jsonRequest("${endpoint.baseUrl}${Protocol.API_PREFIX}$path") ?: throw unexpectedResponse()
        val dto = try {
            ProtocolJson.json.decodeFromString(FileListDto.serializer(), body)
        } catch (e: Exception) {
            throw unexpectedResponse(e)
        }
        return dto.files.mapNotNull { file ->
            if (file.fileId.isBlank()) return@mapNotNull null
            RemoteFileInfo(
                fileId = file.fileId,
                name = FileNamePolicy.sanitize(file.name),
                sizeBytes = file.size?.takeIf { it >= 0 },
                modifiedAtEpochMillis = file.modifiedAt?.let(com.fastlan.qingzhou.backend.protocol.IsoTime::parseToMillis),
                visibility = file.visibility?.let(FileVisibility::fromWire) ?: FileVisibility.PUBLIC
            )
        }
    }

    suspend fun sendOffer(endpoint: HttpEndpoint, offer: OfferRequestDto): OfferAcceptedDto {
        val payload = ProtocolJson.json.encodeToString(OfferRequestDto.serializer(), offer)
        val response = requestWithTimeoutOrConnectFailure {
            client.post("${endpoint.baseUrl}${Protocol.API_PREFIX}/offers") {
                setBody(TextContent(payload, ContentType.Application.Json.withCharset(Charsets.UTF_8)))
            }
        }
        if (!response.status.isSuccess()) throw responseToException(response)
        val text = response.bodyAsText()
        val accepted = try {
            ProtocolJson.json.decodeFromString(OfferAcceptedDto.serializer(), text)
        } catch (e: Exception) {
            throw unexpectedResponse(e)
        }
        if (accepted.status != "accepted") throw unexpectedResponse()
        return accepted
    }

    suspend fun createDownloadRequest(endpoint: HttpEndpoint, request: DownloadRequestDto): DownloadRequestCreatedDto {
        val payload = ProtocolJson.json.encodeToString(DownloadRequestDto.serializer(), request)
        val response = requestWithTimeoutOrConnectFailure {
            client.post("${endpoint.baseUrl}${Protocol.API_PREFIX}/download-requests") {
                setBody(TextContent(payload, ContentType.Application.Json.withCharset(Charsets.UTF_8)))
            }
        }
        if (!response.status.isSuccess()) throw responseToException(response)
        val text = response.bodyAsText()
        return try {
            ProtocolJson.json.decodeFromString(DownloadRequestCreatedDto.serializer(), text)
        } catch (e: Exception) {
            throw unexpectedResponse(e)
        }
    }

    suspend fun getDownloadRequest(endpoint: HttpEndpoint, requestId: String): DownloadRequestStatusDto {
        val url = "${endpoint.baseUrl}${Protocol.API_PREFIX}/download-requests/${requestId.encodeURLPathPart()}"
        val body = jsonRequest(url) ?: throw unexpectedResponse()
        return try {
            ProtocolJson.json.decodeFromString(DownloadRequestStatusDto.serializer(), body)
        } catch (e: Exception) {
            throw unexpectedResponse(e)
        }
    }

    /**
     * Downloads `/api/v1/files/{fileId}/content` as a raw stream.
     *
     * [createSink] is invoked only after a successful response status and headers have been
     * validated, so no receive payload is created for 404/403/409 answers. The sink is completed on
     * success; on failure, cancellation or cancellation of the calling coroutine the caller
     * (backend engine) owns cleanup of the sink.
     */
    suspend fun download(
        endpoint: HttpEndpoint,
        fileId: String,
        publicContent: Boolean = false,
        inviteToken: String? = null,
        createSink: suspend (contentLength: Long?) -> DownloadSink
    ): DownloadedTransfer {
        require(fileId.isNotBlank()) { "fileId must not be blank" }
        val path = if (publicContent) "/public/files" else "/files"
        val url = "${endpoint.baseUrl}${Protocol.API_PREFIX}$path/${fileId.encodeURLPathPart()}/content"
        var streamingStarted = false
        try {
            val request = client.prepareGet(url) {
                if (!publicContent && inviteToken != null) header(Protocol.HEADER_INVITE, inviteToken)
            }
            return request.execute { response ->
                if (!response.status.isSuccess()) throw responseToException(response)

                val mediaType = response.contentType()?.withoutParameters()
                if (mediaType != ContentType.Application.OctetStream) {
                    throw ApiException(ErrorCode.UNSUPPORTED_MEDIA, "对方返回了不支持的响应格式")
                }
                val encoding = response.headers[HttpHeaders.ContentEncoding]
                if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
                    throw ApiException(ErrorCode.UNSUPPORTED_MEDIA, "对方返回了不支持的响应编码")
                }
                val contentLength = response.contentLength()?.takeIf { it >= 0 }
                streamingStarted = true

                val sink = try {
                    createSink(contentLength)
                } catch (e: DestinationUnavailableException) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw ApiException(ErrorCode.DESTINATION_UNAVAILABLE, UserMessages.DESTINATION_UNAVAILABLE, cause = e)
                }

                val channel = response.bodyAsChannel()
                val buffer = ByteArray(bufferBytes) // one buffer per download, reused until EOF
                val decipher: Cipher? = if (!publicContent && inviteToken != null) {
                    InviteCrypto.cipherFor(inviteToken, fileId, Cipher.DECRYPT_MODE)
                } else {
                    null
                }
                val plain = if (decipher != null) ByteArray(bufferBytes) else null
                var total = 0L
                var filled = 0

                // Coalesce socket reads into full-size batches before touching the sink (MediaStore
                // write / decrypt); avoids thousands of tiny writes and context switches per second.
                suspend fun flushBuffer() {
                    if (filled == 0) return
                    try {
                        if (decipher == null || plain == null) {
                            sink.write(buffer, 0, filled)
                            total += filled
                        } else {
                            val produced = decipher.update(buffer, 0, filled, plain, 0)
                            if (produced > 0) {
                                sink.write(plain, 0, produced)
                                total += produced
                            }
                        }
                    } catch (e: DestinationUnavailableException) {
                        throw e
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw ApiException(ErrorCode.DESTINATION_UNAVAILABLE, UserMessages.DESTINATION_UNAVAILABLE, cause = e)
                    } finally {
                        filled = 0
                    }
                }

                while (true) {
                    val read = channel.readAvailable(buffer, filled, buffer.size - filled)
                    if (read == -1) {
                        flushBuffer()
                        break
                    }
                    if (read == 0) continue
                    filled += read
                    if (filled == buffer.size) flushBuffer()
                }
                if (decipher != null) {
                    val tail = decipher.doFinal()
                    if (tail.isNotEmpty()) {
                        try {
                            sink.write(tail, 0, tail.size)
                            total += tail.size
                        } catch (e: DestinationUnavailableException) {
                            throw e
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            throw ApiException(ErrorCode.DESTINATION_UNAVAILABLE, UserMessages.DESTINATION_UNAVAILABLE, cause = e)
                        }
                    }
                }
                if (contentLength != null && total != contentLength) {
                    throw IOException("content length mismatch: expected $contentLength, got $total")
                }
                val savedName = try {
                    sink.complete()
                } catch (e: DestinationUnavailableException) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw ApiException(ErrorCode.DESTINATION_UNAVAILABLE, UserMessages.DESTINATION_UNAVAILABLE, cause = e)
                }
                DownloadedTransfer(total, contentLength, savedName)
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: DestinationUnavailableException) {
            throw ApiException(ErrorCode.DESTINATION_UNAVAILABLE, UserMessages.DESTINATION_UNAVAILABLE, cause = e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostics.log("download failed after streaming=$streamingStarted: ${e.javaClass.simpleName}: ${e.message}")
            val message = if (streamingStarted) UserMessages.CONNECTION_INTERRUPTED else UserMessages.CONNECT_FAILED
            throw ApiException(ErrorCode.INTERNAL_ERROR, message, cause = e)
        }
    }

    override fun close() {
        client.close()
    }

    /** Returns the response body text, or null when the peer rejected the request with an error. */
    private suspend fun jsonRequest(url: String): String? {
        val response = requestWithTimeoutOrConnectFailure { client.get(url) }
        if (!response.status.isSuccess()) throw responseToException(response)
        return response.bodyAsText()
    }

    private suspend fun requestWithTimeoutOrConnectFailure(block: suspend () -> HttpResponse): HttpResponse {
        val response = try {
            withTimeoutOrNull(jsonTimeoutMillis) { block() }
        } catch (e: ApiException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostics.log("request failed: ${e.javaClass.simpleName}: ${e.message}")
            throw ApiException(ErrorCode.INTERNAL_ERROR, UserMessages.CONNECT_FAILED, cause = e)
        }
        return response ?: throw ApiException(ErrorCode.INTERNAL_ERROR, UserMessages.CONNECT_FAILED, debugDetail = "request timeout")
    }

    private suspend fun responseToException(response: HttpResponse): ApiException {
        val status = response.status
        val text = try {
            withContext(Dispatchers.Default) { readErrorBody(response) }
        } catch (_: Exception) {
            ""
        }
        val dto = ProtocolJson.decodeErrorEnvelope(text)
        val code = ErrorCode.fromWire(dto?.code)
        diagnostics.log("peer error status=$status code=${code?.wire}")
        return when (code) {
            null -> ApiException(ErrorCode.INTERNAL_ERROR, "对方返回了无法识别的响应", debugDetail = "http $status")
            ErrorCode.DEVICE_OFFLINE -> ApiException(code, UserMessages.PEER_OFFLINE)
            ErrorCode.FILE_NOT_FOUND -> ApiException(code, UserMessages.SOURCE_UNAVAILABLE)
            ErrorCode.SOURCE_UNREADABLE -> ApiException(code, UserMessages.SOURCE_UNAVAILABLE)
            ErrorCode.OFFER_EXPIRED -> ApiException(code, UserMessages.OFFER_EXPIRED)
            ErrorCode.TRANSFER_IN_PROGRESS -> ApiException(code, "对方正在传输其他文件，请稍后再试")
            ErrorCode.SERVICE_UNAVAILABLE -> ApiException(code, "对方服务暂不可用，请稍后重试")
            ErrorCode.UNSUPPORTED_PROTOCOL -> ApiException(code, "对方应用版本不兼容，请更新后重试")
            else -> ApiException(code)
        }
    }

    private suspend fun readErrorBody(response: HttpResponse): String {
        val channel = response.bodyAsChannel()
        val buffer = ByteArray(1024)
        val out = ByteArrayOutputStream()
        var remaining = Protocol.MAX_ERROR_BODY_BYTES
        while (remaining > 0) {
            val wanted = minOf(buffer.size, remaining)
            val read = channel.readAvailable(buffer, 0, wanted)
            if (read == -1) break
            if (read == 0) continue
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun unexpectedResponse(cause: Throwable? = null): ApiException =
        ApiException(ErrorCode.INTERNAL_ERROR, "对方返回了无法识别的响应", cause = cause)
}
