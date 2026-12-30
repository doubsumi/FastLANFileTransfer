package com.fastlan.qingzhou.backend.relay

import com.fastlan.qingzhou.backend.model.ContentStream
import com.fastlan.qingzhou.backend.model.DiagnosticSink
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.SharedFileInfo
import com.fastlan.qingzhou.backend.protocol.ApiException
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.protocol.ProtocolJson
import com.fastlan.qingzhou.backend.session.BackendConfig
import com.fastlan.qingzhou.backend.transfer.FileNamePolicy
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Serializable
private data class RelayHelloAckDto(
    val type: String = "hello_ack",
    val protocol: Int,
    val chunkBytes: Int,
    val window: Int,
    val heartbeatMs: Long = 10_000L
)

@Serializable
private data class RelayRegisteredFileDto(
    val clientId: String,
    val fileId: String,
    val name: String,
    val size: Long
)

@Serializable
private data class RelayRegisterErrorDto(
    val clientId: String? = null,
    val code: String,
    val message: String
)

@Serializable
private data class RelayRegisteredDto(
    val type: String = "registered",
    val files: List<RelayRegisteredFileDto>,
    val errors: List<RelayRegisterErrorDto> = emptyList()
)

@Serializable
private data class RelayReadDto(
    val type: String = "read",
    val streamId: Int,
    val fileId: String,
    val offset: Long,
    val length: Int
)

@Serializable
private data class RelayAbortDto(
    val type: String = "abort_stream",
    val streamId: Int,
    val reason: String
)

@Serializable
private data class RelayStreamCompleteDto(
    val type: String = "stream_complete",
    val streamId: Int
)

internal sealed interface RelayEvent {
    /** [bytes] may contain the 16-byte frame header; only [payloadOffset]..+[payloadLength] is data. */
    data class Data(
        val offset: Long,
        val bytes: ByteArray,
        val payloadOffset: Int = 0,
        val payloadLength: Int = bytes.size
    ) : RelayEvent
    data class Error(val code: String, val message: String? = null) : RelayEvent
}

internal class RelayEntry(
    val fileId: String,
    val sessionId: String,
    val clientId: String,
    val name: String,
    val sizeBytes: Long,
    val modifiedAtEpochMillis: Long,
    var activeStreams: Int = 0
)

internal class RelaySession(
    val id: String,
    val remoteAddress: String,
    val socket: DefaultWebSocketServerSession
) {
    val sendMutex = Mutex()
    val filesByClientId = HashMap<String, String>()
    val streams = HashMap<Int, RelayStream>()
    var helloDone = false
    var nextStreamId = 1
}

internal class RelayStream(
    val streamId: Int,
    val session: RelaySession,
    val entry: RelayEntry,
    val chunkBytes: Int,
    val stallTimeoutMillis: Long
) {
    val events = LinkedBlockingQueue<RelayEvent>()
    var nextRequestOffset = 0L
    var pendingRequestOffset = 0L
    var pendingRequestLength = 0
    var pendingRequest = false
    var expectedDeliveryOffset = 0L
    var deliveredBytes = 0L
    var failedCode: String? = null
    var closed = false
}

private class CloseSessionException(val code: Short, val reason: String) : Exception(reason)

/**
 * In-memory registry of browser online sources plus the WebSocket relay that pulls chunks from the
 * uploader's browser only when a downloader actually reads them. Nothing here touches the disk.
 */
class BrowserRelayHub(
    private val scope: CoroutineScope,
    private val config: BackendConfig,
    private val diagnostics: DiagnosticSink = DiagnosticSink.NONE,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()
    private val sessions = HashMap<String, RelaySession>()
    private val entries = LinkedHashMap<String, RelayEntry>()
    private var totalActiveStreams = 0

    private val _files = kotlinx.coroutines.flow.MutableStateFlow<List<SharedFileInfo>>(emptyList())
    val files: kotlinx.coroutines.flow.StateFlow<List<SharedFileInfo>> = _files

    fun snapshot(): List<SharedFileInfo> = _files.value

    fun findByFileId(fileId: String): SharedFileInfo? = synchronized(lock) {
        entries[fileId]?.let { toSharedInfo(it) }
    }

    private fun toSharedInfo(entry: RelayEntry): SharedFileInfo = SharedFileInfo(
        fileId = entry.fileId,
        name = entry.name,
        sizeBytes = entry.sizeBytes,
        modifiedAtEpochMillis = entry.modifiedAtEpochMillis,
        visibility = FileVisibility.PUBLIC
    )

    private fun publishLocked() {
        _files.value = entries.values.map(::toSharedInfo)
    }

    // ---------------------------------------------------------------------------------------------
    // WebSocket session handling
    // ---------------------------------------------------------------------------------------------

    suspend fun handleSession(socket: DefaultWebSocketServerSession, remoteAddress: String) {
        val session = RelaySession(UUID.randomUUID().toString(), remoteAddress, socket)
        synchronized(lock) { sessions[session.id] = session }
        try {
            for (frame in socket.incoming) {
                when (frame) {
                    is Frame.Text -> handleText(session, frame.readText())
                    is Frame.Binary -> handleBinary(session, frame.readBytes())
                    is Frame.Close -> break
                    else -> Unit
                }
            }
        } catch (e: CloseSessionException) {
            runCatching { socket.close(CloseReason(e.code, e.reason)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics.log("relay session failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            removeSession(session, "SOURCE_OFFLINE")
            runCatching { socket.close(CloseReason(CloseReason.Codes.NORMAL, "closed")) }
        }
    }

    private suspend fun handleText(session: RelaySession, text: String) {
        if (text.length > Protocol.RELAY_MAX_CONTROL_CHARS) {
            throw CloseSessionException(4000, "control message too large")
        }
        val obj = try {
            ProtocolJson.json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: throw CloseSessionException(4000, "bad message")
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw CloseSessionException(4000, "missing type")
        when (type) {
            "hello" -> handleHello(session, obj)
            "register" -> handleRegister(session, obj)
            "unregister" -> handleUnregister(session, obj)
            "stream_error" -> handleStreamError(session, obj)
            else -> throw CloseSessionException(4000, "unknown type")
        }
    }

    private suspend fun handleHello(session: RelaySession, obj: JsonObject) {
        val version = (obj["protocol"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: throw CloseSessionException(4000, "missing protocol")
        if (version != Protocol.RELAY_PROTOCOL_VERSION) {
            throw CloseSessionException(4001, "unsupported protocol")
        }
        synchronized(lock) { session.helloDone = true }
        sendText(
            session,
            ProtocolJson.json.encodeToString(
                RelayHelloAckDto.serializer(),
                RelayHelloAckDto(
                    protocol = Protocol.RELAY_PROTOCOL_VERSION,
                    chunkBytes = config.relayChunkBytes,
                    window = config.relayWindow
                )
            )
        )
    }

    private suspend fun handleRegister(session: RelaySession, obj: JsonObject) {
        if (!synchronized(lock) { session.helloDone }) throw CloseSessionException(4000, "hello required")
        val filesArray = obj["files"] as? JsonArray ?: throw CloseSessionException(4000, "missing files")
        val accepted = ArrayList<RelayRegisteredFileDto>()
        val errors = ArrayList<RelayRegisterErrorDto>()
        val batchClientIds = HashSet<String>()
        for (element in filesArray) {
            val fileObj = element as? JsonObject
            if (fileObj == null) {
                errors += RelayRegisterErrorDto(null, "INVALID_REQUEST", "文件信息无效")
                continue
            }
            val clientId = (fileObj["clientId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (clientId.isNullOrBlank() || clientId.length > Protocol.MAX_ID_LENGTH) {
                errors += RelayRegisterErrorDto(clientId, "INVALID_REQUEST", "文件标识无效")
                continue
            }
            if (!batchClientIds.add(clientId)) {
                errors += RelayRegisterErrorDto(clientId, "INVALID_REQUEST", "文件标识重复")
                continue
            }
            val rawName = (fileObj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (rawName.isNullOrBlank() || rawName.length > Protocol.RELAY_MAX_FILE_NAME_CHARS ||
                rawName.any { it.code < 0x20 || it.code == 0x7F }
            ) {
                errors += RelayRegisterErrorDto(clientId, "INVALID_REQUEST", "文件名无效")
                continue
            }
            val size = (fileObj["size"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            if (size == null || size < 0L) {
                errors += RelayRegisterErrorDto(clientId, "INVALID_REQUEST", "文件大小无效")
                continue
            }
            val modifiedAt = (fileObj["lastModified"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                ?.takeIf { it >= 0L } ?: clock()
            val safeName = FileNamePolicy.sanitize(rawName.trim())
            if (safeName.isBlank()) {
                errors += RelayRegisterErrorDto(clientId, "INVALID_REQUEST", "文件名无效")
                continue
            }
            val created: RelayEntry? = synchronized(lock) {
                if (session.filesByClientId.containsKey(clientId)) {
                    null
                } else {
                    val entry = RelayEntry(
                        fileId = UUID.randomUUID().toString(),
                        sessionId = session.id,
                        clientId = clientId,
                        name = safeName,
                        sizeBytes = size,
                        modifiedAtEpochMillis = modifiedAt
                    )
                    session.filesByClientId[clientId] = entry.fileId
                    entries[entry.fileId] = entry
                    publishLocked()
                    entry
                }
            }
            if (created == null) {
                errors += RelayRegisterErrorDto(clientId, "INVALID_REQUEST", "文件标识重复")
            } else {
                accepted += RelayRegisteredFileDto(clientId, created.fileId, created.name, created.sizeBytes)
            }
        }
        sendText(
            session,
            ProtocolJson.json.encodeToString(
                RelayRegisteredDto.serializer(),
                RelayRegisteredDto(files = accepted, errors = errors)
            )
        )
    }

    private suspend fun handleUnregister(session: RelaySession, obj: JsonObject) {
        val ids = obj["fileIds"] as? JsonArray ?: throw CloseSessionException(4000, "missing fileIds")
        val toRemove = ArrayList<String>()
        synchronized(lock) {
            for (element in ids) {
                val id = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                val entry = entries[id] ?: continue
                if (entry.sessionId == session.id) toRemove += id
            }
            for (id in toRemove) removeEntryLocked(id, "UNREGISTERED")
        }
    }

    private fun handleStreamError(session: RelaySession, obj: JsonObject) {
        val streamId = (obj["streamId"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return
        val code = (obj["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "SOURCE_READ_FAILED"
        val message = (obj["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        synchronized(lock) {
            val stream = session.streams[streamId] ?: return
            stream.failedCode = code
            stream.events.offer(RelayEvent.Error(code, message))
            if (code == "FILE_CHANGED" || code == "UNKNOWN_FILE") {
                removeEntryLocked(stream.entry.fileId, code)
            }
        }
    }

    private fun handleBinary(session: RelaySession, bytes: ByteArray) {
        if (bytes.size < 16) return
        val header = ByteBuffer.wrap(bytes)
        val streamId = header.int
        val flags = header.get().toInt() and 0xFF
        header.get()
        header.get()
        header.get()
        val offset = header.long
        val payloadLength = bytes.size - 16
        if (flags != 0 || payloadLength <= 0 || payloadLength > config.relayChunkBytes) {
            abortStreamById(session, streamId, "PROTOCOL_ERROR")
            return
        }
        // Keep one frame buffer: RelayInputStream slices payloadOffset=16 directly instead of
        // allocating and copying a second payload array per chunk.
        synchronized(lock) {
            val stream = session.streams[streamId] ?: return
            if (stream.closed || stream.failedCode != null) return
            val entry = stream.entry
            val withinRequested = offset >= 0L && offset + payloadLength <= stream.nextRequestOffset
            val matchesExpected = offset == stream.expectedDeliveryOffset
            val withinFile = offset + payloadLength <= entry.sizeBytes
            if (!withinRequested || !matchesExpected || !withinFile) {
                stream.failedCode = "FILE_CHANGED"
                stream.events.offer(RelayEvent.Error("FILE_CHANGED", "文件分片顺序或大小不一致"))
                return
            }
            stream.expectedDeliveryOffset = offset + payloadLength
            stream.events.offer(RelayEvent.Data(offset, bytes, 16, payloadLength))
        }
    }

    private fun abortStreamById(session: RelaySession, streamId: Int, code: String) {
        val stream = synchronized(lock) { session.streams[streamId] } ?: return
        stream.failedCode = code
        stream.events.offer(RelayEvent.Error(code))
        scope.launch {
            sendTextBestEffort(stream.session, abortJson(streamId, "PROTOCOL_ERROR"))
        }
    }

    private suspend fun sendText(session: RelaySession, text: String) {
        try {
            session.sendMutex.withLock { session.socket.send(Frame.Text(text)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw IOException("relay websocket send failed", e)
        }
    }

    private suspend fun sendTextBestEffort(session: RelaySession, text: String) {
        runCatching { sendText(session, text) }
            .onFailure { diagnostics.log("relay send failed: ${it.javaClass.simpleName}") }
    }

    private fun abortJson(streamId: Int, reason: String): String =
        ProtocolJson.json.encodeToString(RelayAbortDto.serializer(), RelayAbortDto(streamId = streamId, reason = reason))

    private fun completeJson(streamId: Int): String =
        ProtocolJson.json.encodeToString(RelayStreamCompleteDto.serializer(), RelayStreamCompleteDto(streamId = streamId))

    private fun removeSession(session: RelaySession, code: String) {
        val toNotify = ArrayList<Pair<RelaySession, String>>()
        synchronized(lock) {
            if (sessions.remove(session.id) == null) return
            val entriesToRemove = entries.values.filter { it.sessionId == session.id }.map { it.fileId }
            for (fileId in entriesToRemove) removeEntryLocked(fileId, code, closeSocket = false)
            session.streams.clear()
            session.filesByClientId.clear()
            publishLocked()
        }
        // Nothing to send: the browser socket is already gone/closed.
    }

    private fun removeEntryLocked(fileId: String, code: String, closeSocket: Boolean = false) {
        val entry = entries.remove(fileId) ?: return
        val session = sessions[entry.sessionId]
        if (session != null) {
            session.filesByClientId.remove(entry.clientId)
            val affected = session.streams.values.filter { it.entry.fileId == fileId }
            for (stream in affected) {
                stream.failedCode = code
                stream.events.offer(RelayEvent.Error(code))
                detachStreamLocked(stream)
            }
        }
        publishLocked()
    }

    private fun detachStreamLocked(stream: RelayStream) {
        if (stream.closed) return
        stream.closed = true
        stream.session.streams.remove(stream.streamId)
        stream.entry.activeStreams = (stream.entry.activeStreams - 1).coerceAtLeast(0)
        totalActiveStreams = (totalActiveStreams - 1).coerceAtLeast(0)
    }

    // ---------------------------------------------------------------------------------------------
    // Relay streams (download side)
    // ---------------------------------------------------------------------------------------------

    suspend fun openStream(fileId: String): RelayContentStream {
        val stream: RelayStream
        val entryName: String
        val entrySize: Long
        synchronized(lock) {
            val entry = entries[fileId] ?: throw ApiException(ErrorCode.FILE_NOT_FOUND)
            val session = sessions[entry.sessionId] ?: run {
                entries.remove(fileId)
                publishLocked()
                throw ApiException(ErrorCode.FILE_NOT_FOUND)
            }
            if (entry.activeStreams >= config.relayMaxStreamsPerFile ||
                session.streams.size >= config.relayMaxStreamsPerSession ||
                totalActiveStreams >= config.relayMaxStreamsGlobal
            ) {
                throw ApiException(ErrorCode.SOURCE_BUSY)
            }
            var streamId = session.nextStreamId++
            if (streamId <= 0) {
                session.nextStreamId = 2
                streamId = 1
            }
            stream = RelayStream(
                streamId = streamId,
                session = session,
                entry = entry,
                chunkBytes = config.relayChunkBytes,
                stallTimeoutMillis = config.relayStreamStallTimeoutMillis
            )
            session.streams[streamId] = stream
            entry.activeStreams++
            totalActiveStreams++
            entryName = entry.name
            entrySize = entry.sizeBytes
        }
        if (entrySize == 0L) {
            return RelayContentStream(entryName, entrySize, RelayInputStream(this, stream))
        }
        try {
            sendInitialReads(stream)
            val first = withContext(Dispatchers.IO) {
                stream.events.poll(stream.stallTimeoutMillis, TimeUnit.MILLISECONDS)
            }
            when (first) {
                null -> {
                    finishStream(stream, abortReason = "SOURCE_TIMEOUT")
                    throw ApiException(ErrorCode.SOURCE_READ_FAILED, "文件源响应超时，请确认上传者页面仍保持打开")
                }
                is RelayEvent.Error -> {
                    finishStream(stream, abortReason = "SOURCE_ERROR")
                    throw mapSourceError(first.code, first.message)
                }
                is RelayEvent.Data -> {
                    val input = RelayInputStream(this, stream)
                    input.prime(first)
                    return RelayContentStream(entryName, entrySize, input)
                }
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: CancellationException) {
            finishStream(stream, abortReason = "CANCELLED")
            throw e
        } catch (e: Throwable) {
            finishStream(stream, abortReason = "SOURCE_ERROR")
            throw ApiException(ErrorCode.SOURCE_READ_FAILED, cause = e)
        }
    }

    private fun mapSourceError(code: String, message: String?): ApiException = when (code) {
        "FILE_CHANGED" -> ApiException(ErrorCode.FILE_CHANGED, message ?: ErrorCode.FILE_CHANGED.userMessage)
        "UNKNOWN_FILE" -> ApiException(ErrorCode.FILE_NOT_FOUND)
        else -> ApiException(ErrorCode.SOURCE_READ_FAILED, message ?: ErrorCode.SOURCE_READ_FAILED.userMessage)
    }

    private suspend fun sendInitialReads(stream: RelayStream) {
        repeat(config.relayWindow) {
            if (!issueNextRead(stream)) return
        }
    }

    /**
     * Sends one `read` request for [stream] at its next unrequested offset. Returns false when the
     * whole file has already been requested. Must be called sequentially per stream.
     */
    internal suspend fun issueNextRead(stream: RelayStream): Boolean {
        val request: RelayReadDto? = synchronized(lock) {
            if (stream.closed || stream.failedCode != null) return false
            val offset = stream.nextRequestOffset
            val size = stream.entry.sizeBytes
            if (offset >= size) return false
            val length = minOf(stream.chunkBytes.toLong(), size - offset).toInt()
            stream.nextRequestOffset = offset + length
            RelayReadDto(
                streamId = stream.streamId,
                fileId = stream.entry.fileId,
                offset = offset,
                length = length
            )
        }
        if (request == null) return false
        return try {
            sendText(stream.session, ProtocolJson.json.encodeToString(RelayReadDto.serializer(), request))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(lock) {
                stream.failedCode = "SOURCE_OFFLINE"
                stream.events.offer(RelayEvent.Error("SOURCE_OFFLINE"))
            }
            false
        }
    }

    /** Dispatches the next read without blocking the HTTP input thread on WebSocket send. */
    internal fun requestNextAsync(stream: RelayStream) {
        scope.launch { runCatching { issueNextRead(stream) } }
    }

    /** Closes a relay stream, sending stream_complete when all bytes were delivered. */
    internal fun closeStream(stream: RelayStream, reason: String = "DOWNLOADER_ABORTED") {
        val completed: Boolean
        synchronized(lock) {
            if (stream.closed) return
            completed = stream.failedCode == null && stream.deliveredBytes >= stream.entry.sizeBytes
            detachStreamLocked(stream)
        }
        val session = stream.session
        val text = if (completed) completeJson(stream.streamId) else abortJson(stream.streamId, reason)
        scope.launch { sendTextBestEffort(session, text) }
    }

    private fun finishStream(stream: RelayStream, abortReason: String) {
        val text: String
        synchronized(lock) {
            if (stream.closed) return
            text = abortJson(stream.streamId, abortReason)
            detachStreamLocked(stream)
        }
        val session = stream.session
        scope.launch { sendTextBestEffort(session, text) }
    }

    suspend fun closeAll() {
        val sockets: List<DefaultWebSocketServerSession>
        synchronized(lock) {
            for (stream in sessions.values.flatMap { it.streams.values }) {
                stream.failedCode = "SOURCE_OFFLINE"
                stream.events.offer(RelayEvent.Error("SOURCE_OFFLINE"))
                if (!stream.closed) {
                    stream.closed = true
                    stream.entry.activeStreams = (stream.entry.activeStreams - 1).coerceAtLeast(0)
                    totalActiveStreams = (totalActiveStreams - 1).coerceAtLeast(0)
                }
            }
            sockets = sessions.values.map { it.socket }
            sessions.clear()
            entries.clear()
            totalActiveStreams = 0
            publishLocked()
        }
        for (socket in sockets) {
            runCatching { socket.close(CloseReason(CloseReason.Codes.GOING_AWAY, "sharing stopped")) }
        }
    }

    internal class RelayInputStream(
        private val hub: BrowserRelayHub,
        internal val stream: RelayStream
    ) : InputStream() {
        private var currentChunk: ByteArray? = null
        private var currentChunkOffset = 0
        private var currentChunkLength = 0
        private var currentPos = 0
        private var closed = false

        internal fun prime(data: RelayEvent.Data) {
            currentChunk = data.bytes
            currentChunkOffset = data.payloadOffset
            currentChunkLength = data.payloadLength
            currentPos = 0
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else (one[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed) throw IOException("relay stream closed")
            if (len == 0) return 0
            if (currentChunk == null) {
                if (stream.deliveredBytes >= stream.entry.sizeBytes) return -1
                val event = stream.events.poll(stream.stallTimeoutMillis, TimeUnit.MILLISECONDS)
                    ?: throw IOException("relay source timeout")
                when (event) {
                    is RelayEvent.Error -> throw IOException("relay source error: ${event.code}")
                    is RelayEvent.Data -> {
                        prime(event)
                    }
                }
            }
            val chunk = currentChunk!!
            val available = currentChunkLength - currentPos
            val count = minOf(len, available)
            System.arraycopy(chunk, currentChunkOffset + currentPos, b, off, count)
            currentPos += count
            synchronized(hub.lock) { stream.deliveredBytes += count }
            if (currentPos >= currentChunkLength) {
                currentChunk = null
                currentChunkOffset = 0
                currentChunkLength = 0
                currentPos = 0
                hub.requestNextAsync(stream)
            }
            return count
        }

        override fun close() {
            if (closed) return
            closed = true
            currentChunk = null
            hub.closeStream(stream)
        }
    }
}

/** Content stream adapter handed to the existing pumpUpload / receive pipeline. */
class RelayContentStream internal constructor(
    val relayName: String,
    override val lengthBytes: Long,
    private val relayInput: BrowserRelayHub.RelayInputStream
) : ContentStream {
    override val input: InputStream = relayInput
    override fun close() {
        runCatching { relayInput.close() }
    }
}


