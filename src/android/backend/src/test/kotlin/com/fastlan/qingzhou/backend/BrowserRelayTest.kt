package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.session.BackendConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Minimal in-process browser source speaking the qingzhou-relay.v1 WebSocket protocol. */
private class FakeBrowserSource(
    private val port: Int,
    private val files: List<FakeFile>,
    private val failOnRead: ((FakeFile, Long) -> String?)? = null,
    private val respondToReads: Boolean = true,
    private val delayPerChunkMillis: Long = 0L
) {
    data class FakeFile(
        val clientId: String,
        val name: String,
        val data: ByteArray,
        val lastModified: Long = 1_798_620_000_000L
    )

    private val client = HttpClient(CIO) { install(WebSockets) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val registeredDeferred = CompletableDeferred<Map<String, String>>()
    private val fileIdToFile = ConcurrentHashMap<String, FakeFile>()
    @Volatile private var session: DefaultClientWebSocketSession? = null
    @Volatile var job: Job? = null
    @Volatile var readRequests = 0
        private set

    suspend fun awaitRegistered(): Map<String, String> = registeredDeferred.await()

    fun start() {
        job = scope.launch {
            try {
                client.webSocket(host = "127.0.0.1", port = port, path = "/api/v1/browser-source") {
                    session = this
                    send(Frame.Text("""{"type":"hello","protocol":1,"client":"test-browser"}"""))
                    for (frame in incoming) {
                        when (frame) {
                            is Frame.Text -> handleText(this, frame.readText())
                            is Frame.Close -> break
                            else -> Unit
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Test teardown closes the connection.
            }
        }
    }

    private suspend fun handleText(socket: DefaultClientWebSocketSession, text: String) {
        val obj = Json.parseToJsonElement(text) as? JsonObject ?: return
        when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
            "hello_ack" -> {
                val array = buildJsonArray {
                    files.forEach { file ->
                        addJsonObject {
                            put("clientId", file.clientId)
                            put("name", file.name)
                            put("size", file.data.size.toLong())
                            put("lastModified", file.lastModified)
                        }
                    }
                }
                val register = buildJsonObject {
                    put("type", "register")
                    put("files", array)
                }
                socket.send(Frame.Text(register.toString()))
            }
            "registered" -> {
                val map = HashMap<String, String>()
                (obj["files"] as? JsonArray)?.forEach { element ->
                    val item = element as? JsonObject ?: return@forEach
                    val clientId = (item["clientId"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                    val fileId = (item["fileId"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                    map[clientId] = fileId
                    files.firstOrNull { it.clientId == clientId }?.let { fileIdToFile[fileId] = it }
                }
                registeredDeferred.complete(map)
            }
            "read" -> {
                if (!respondToReads) return
                readRequests++
                val streamId = (obj["streamId"] as? JsonPrimitive)?.intOrNull ?: return
                val fileId = (obj["fileId"] as? JsonPrimitive)?.contentOrNull ?: return
                val offset = (obj["offset"] as? JsonPrimitive)?.longOrNull ?: return
                val length = (obj["length"] as? JsonPrimitive)?.intOrNull ?: return
                val file = fileIdToFile[fileId]
                if (file == null) {
                    sendStreamError(socket, streamId, "UNKNOWN_FILE")
                    return
                }
                if (delayPerChunkMillis > 0) delay(delayPerChunkMillis)
                val failure = failOnRead?.invoke(file, offset)
                if (failure != null) {
                    sendStreamError(socket, streamId, failure)
                    return
                }
                val start = offset.toInt()
                val end = minOf(start + length, file.data.size)
                if (start < 0 || start >= end) {
                    sendStreamError(socket, streamId, "FILE_CHANGED")
                    return
                }
                val payload = ByteArray(end - start)
                System.arraycopy(file.data, start, payload, 0, payload.size)
                val frame = ByteArray(16 + payload.size)
                val header = ByteBuffer.wrap(frame)
                header.putInt(streamId)
                header.put(0)
                header.put(0)
                header.put(0)
                header.put(0)
                header.putLong(offset)
                System.arraycopy(payload, 0, frame, 16, payload.size)
                socket.send(Frame.Binary(true, frame))
            }
            else -> Unit
        }
    }

    private suspend fun sendStreamError(socket: DefaultClientWebSocketSession, streamId: Int, code: String) {
        val message = buildJsonObject {
            put("type", "stream_error")
            put("streamId", streamId)
            put("code", code)
            put("message", "test source error")
        }
        socket.send(Frame.Text(message.toString()))
    }

    fun close() {
        runCatching { scope.launch { session?.close(CloseReason(CloseReason.Codes.NORMAL, "bye")) } }
        job?.cancel()
        client.close()
        scope.cancel()
    }
}

class BrowserRelayTest {
    private fun encodeName(name: String): String =
        URLEncoder.encode(name, Charsets.UTF_8.name()).replace("+", "%20")

    private fun uploadLegacy(url: String, body: ByteArray): HttpResponse<ByteArray> {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/octet-stream")
            .header("X-File-Name", encodeName("legacy.bin"))
            .POST(HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(body) })
        return rawHttp.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private suspend fun shutdown(rig: EngineRig) {
        runCatching { rig.engine.stopToBackground() }
        runCatching { rig.engine.shutdown() }
    }

    @Test
    fun relayFileIsRegisteredListedAndDownloadedWithoutHostDiskCopy() = runBlocking {
        val receiveStore = MemoryReceiveStore()
        val rig = buildEngine("Phone-A", receiveStore)
        rig.engine.startForeground()
        val port = rig.engine.status.value.httpPort!!
        val url = "http://127.0.0.1:$port"
        val data = ByteArray(180_000) { ((it * 7 + 3) and 0xFF).toByte() }
        val source = FakeBrowserSource(
            port,
            listOf(
                FakeBrowserSource.FakeFile("c-1", "网页上传 报告.pdf", data),
                FakeBrowserSource.FakeFile("c-2", "空文件.txt", ByteArray(0))
            )
        )
        try {
            source.start()
            val ids = withTimeout(10_000) { source.awaitRegistered() }
            val fileId = ids.getValue("c-1")
            val zeroId = ids.getValue("c-2")

            // Public channel lists both relay files; they never enter the published list.
            assertEquals(2, rig.engine.relayFiles.value.size)
            assertTrue(rig.engine.publishedFiles.value.isEmpty())
            assertEquals("{\"files\":[]}", httpGet("$url/api/v1/files").body().toString(Charsets.UTF_8))
            val listing = httpGet("$url/api/v1/public/files").body().toString(Charsets.UTF_8)
            assertTrue(listing, listing.contains("\"fileId\":\"$fileId\""))
            assertTrue(listing, listing.contains("\"name\":\"网页上传 报告.pdf\""))
            assertTrue(listing, listing.contains("\"size\":${data.size}"))
            val webListing = httpGet("$url/api/v1/web/files").body().toString(Charsets.UTF_8)
            assertTrue(webListing, webListing.contains("\"onlineSource\":true"))
            assertTrue(webListing, webListing.contains("\"local\":true"))

            // Download streams chunks pulled from the browser source; no host-side payload files.
            val download = httpGet("$url/api/v1/public/files/$fileId/content")
            assertEquals(200, download.statusCode())
            assertArrayEquals(data, download.body())
            assertEquals("application/octet-stream", download.headers().firstValue("Content-Type").orElse(""))
            assertEquals("no-store", download.headers().firstValue("Cache-Control").orElse(""))
            val disposition = download.headers().firstValue("Content-Disposition").orElse("")
            assertTrue(disposition, disposition.contains("filename*=UTF-8''"))
            assertTrue(disposition, disposition.contains("%E7%BD%91%E9%A1%B5%E4%B8%8A%E4%BC%A0%20%E6%8A%A5%E5%91%8A.pdf"))
            assertTrue(source.readRequests > 0)

            // Zero-byte file works without reading any chunk.
            val zero = httpGet("$url/api/v1/public/files/$zeroId/content")
            assertEquals(200, zero.statusCode())
            assertEquals(0, zero.body().size)

            // The host app's own download saves the user's copy via the normal receive store only.
            val saved = rig.engine.downloadRelayFileToReceive(fileId)
            assertTrue("unexpected $saved", saved is TransferOutcome.Completed)
            saved as TransferOutcome.Completed
            assertEquals("网页上传 报告.pdf", saved.savedFileName)
            assertEquals(data.size.toLong(), saved.bytes)
            assertArrayEquals(data, receiveStore.committedBytes("网页上传 报告.pdf"))
            assertTrue(rig.engine.relayFiles.value.any { it.fileId == fileId })

            // Old raw-stream upload endpoint is gone and creates nothing.
            val legacy = uploadLegacy("$url/api/v1/public/files", ByteArray(128) { 1 })
            assertEquals(410, legacy.statusCode())
            assertEquals("BROWSER_UPLOAD_DEPRECATED", jsonField(legacy.body().toString(Charsets.UTF_8), "code"))
            assertEquals(2, rig.engine.relayFiles.value.size)
            assertEquals(1, receiveStore.createdCount)

            // Closing the uploader page removes the relay entries immediately.
            source.close()
            waitUntil(5_000, "relay entries removed after browser disconnect") {
                rig.engine.relayFiles.value.isEmpty()
            }
            assertEquals(404, httpGet("$url/api/v1/public/files/$fileId/content").statusCode())
            assertEquals("{\"files\":[]}", httpGet("$url/api/v1/public/files").body().toString(Charsets.UTF_8))
        } finally {
            source.close()
            shutdown(rig)
        }
    }

    @Test
    fun sourceFileChangeReturns409AndRemovesEntry() = runBlocking {
        val receiveStore = MemoryReceiveStore()
        val rig = buildEngine("Phone-A", receiveStore)
        rig.engine.startForeground()
        val port = rig.engine.status.value.httpPort!!
        val url = "http://127.0.0.1:$port"
        val source = FakeBrowserSource(
            port,
            listOf(FakeBrowserSource.FakeFile("c-1", "changed.bin", ByteArray(2048) { 5 })),
            failOnRead = { _, _ -> "FILE_CHANGED" }
        )
        try {
            source.start()
            val ids = withTimeout(10_000) { source.awaitRegistered() }
            val fileId = ids.getValue("c-1")
            val response = httpGet("$url/api/v1/public/files/$fileId/content")
            assertEquals(409, response.statusCode())
            assertEquals("FILE_CHANGED", jsonField(response.body().toString(Charsets.UTF_8), "code"))
            waitUntil(3_000, "changed file removed from relay list") {
                rig.engine.relayFiles.value.none { it.fileId == fileId }
            }
            assertEquals(0, receiveStore.createdCount)
        } finally {
            source.close()
            shutdown(rig)
        }
    }

    @Test
    fun stoppingSharingClearsRelayEntriesAndFailsPendingDownloads() = runBlocking {
        val receiveStore = MemoryReceiveStore()
        val config = BackendConfig(relayStreamStallTimeoutMillis = 5_000L)
        val rig = buildEngine("Phone-A", receiveStore, config = config)
        rig.engine.startForeground()
        val port = rig.engine.status.value.httpPort!!
        val url = "http://127.0.0.1:$port"
        // The source registers but never answers read requests, so the content request waits for
        // its first chunk until stopToBackground cancels relay sessions.
        val source = FakeBrowserSource(
            port,
            listOf(FakeBrowserSource.FakeFile("c-1", "slow.bin", ByteArray(4096) { 7 })),
            respondToReads = false
        )
        try {
            source.start()
            val ids = withTimeout(10_000) { source.awaitRegistered() }
            val fileId = ids.getValue("c-1")
            val pending = async(Dispatchers.IO) {
                runCatching { httpGet("$url/api/v1/public/files/$fileId/content") }
            }
            delay(300)
            rig.engine.stopToBackground()
            assertTrue(rig.engine.relayFiles.value.isEmpty())
            assertEquals(ServiceState.OFFLINE, rig.engine.status.value.state)
            val result = withTimeout(5_000) { pending.await() }
            val status = result.getOrNull()?.statusCode()
            assertTrue("download should not succeed, was $status", status == null || status >= 400)
            assertEquals(0, receiveStore.createdCount)
        } finally {
            source.close()
            shutdown(rig)
        }
    }
}
