package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.protocol.IsoTime
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.protocol.UserMessages
import com.fastlan.qingzhou.backend.session.BackendConfig
import com.fastlan.qingzhou.backend.session.RemoteFilesOutcome
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class DownloadRequestTest {
    private class Pair(
        val a: EngineRig,
        val b: EngineRig,
        val storeB: MemoryReceiveStore
    ) {
        val engineA get() = a.engine
        val engineB get() = b.engine
        val portA get() = engineA.status.value.httpPort!!
        val urlA get() = "http://127.0.0.1:$portA"
        val urlB get() = "http://127.0.0.1:${engineB.status.value.httpPort!!}"

        suspend fun shutdown() {
            runCatching { engineB.stopToBackground() }
            runCatching { engineA.stopToBackground() }
            runCatching { engineB.shutdown() }
            runCatching { engineA.shutdown() }
        }
    }

    private suspend fun startPair(
        configA: BackendConfig = BackendConfig(),
        configB: BackendConfig = BackendConfig()
    ): Pair {
        val a = buildEngine("PC-A", MemoryReceiveStore(), config = configA)
        val bStore = MemoryReceiveStore()
        val b = buildEngine("Phone-B", bStore, config = configB)
        a.engine.startForeground()
        b.engine.startForeground()
        connectDevices(a, b)
        connectDevices(b, a)
        return Pair(a, b, bStore)
    }

    private fun downloadRequestJson(
        requestId: String,
        requesterDeviceId: String,
        requesterDeviceName: String = "Phone-B",
        fileId: String
    ): String =
        """{"requestId":"$requestId","requesterDeviceId":"$requesterDeviceId","requesterDeviceName":"$requesterDeviceName","fileId":"$fileId"}"""

    @Test
    fun privateFileIsVisibleButDownloadRequiresApprovalAndIsEncrypted() = runBlocking {
        val pair = startPair()
        try {
            val data = ByteArray(300_000) { ((it * 19 + 7) and 0xFF).toByte() }
            val source = BytesSource("private.bin", data = data, chunkSize = 70_000)
            val published = pair.engineA.publish(source) // private by default
            assertEquals(FileVisibility.PRIVATE, published.visibility)

            // Device detail now lists the private file with its visibility; public channel still hides it.
            val listing = httpGet("${pair.urlA}/api/v1/files")
            assertEquals(200, listing.statusCode())
            assertEquals("*", listing.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
            val listingText = listing.body().toString(Charsets.UTF_8)
            assertTrue(listingText, listingText.contains("\"fileId\":\"${published.fileId}\""))
            assertTrue(listingText, listingText.contains("\"visibility\":\"private\""))
            assertEquals("{\"files\":[]}", httpGet("${pair.urlA}/api/v1/public/files").body().toString(Charsets.UTF_8))

            // Content remains blocked until the source user approves.
            val noInvite = httpGet("${pair.urlA}/api/v1/files/${published.fileId}/content")
            assertEquals(403, noInvite.statusCode())
            assertEquals("INVITE_INVALID", jsonField(noInvite.body().toString(Charsets.UTF_8), "code"))
            assertEquals(0, source.openCount.get())

            val waiting = AtomicBoolean(false)
            val requestTask = async {
                pair.engineB.downloadRemoteFileWithRequest(
                    pair.engineA.localDevice.deviceId,
                    published.fileId,
                    published.name,
                    published.sizeBytes
                ) { waiting.set(true) }
            }
            waitUntil(description = "source receives download request") {
                waiting.get() && pair.engineA.incomingDownloadRequests.value.size == 1
            }
            val request = pair.engineA.incomingDownloadRequests.value.single()
            assertEquals(FileVisibility.PRIVATE, pair.engineA.publishedFiles.value.single().visibility)
            assertEquals(pair.engineB.localDevice.deviceId, request.requesterDeviceId)
            assertEquals("Phone-B", request.requesterDeviceName)
            assertEquals(published.fileId, request.fileId)
            assertEquals("private.bin", request.fileName)
            assertEquals("127.0.0.1", request.requesterAddress)
            assertEquals(0, source.openCount.get())

            // Polling before a decision returns pending; duplicate requestId is rejected.
            val pending = httpGet("${pair.urlA}/api/v1/download-requests/${request.requestId}")
            assertEquals(200, pending.statusCode())
            assertEquals("pending", jsonField(pending.body().toString(Charsets.UTF_8), "status"))
            assertEquals("*", pending.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
            val duplicate = httpPost(
                "${pair.urlA}/api/v1/download-requests",
                downloadRequestJson(request.requestId, pair.engineB.localDevice.deviceId, fileId = published.fileId)
            )
            assertEquals(409, duplicate.statusCode())
            assertEquals("DUPLICATE_REQUEST", jsonField(duplicate.body().toString(Charsets.UTF_8), "code"))

            // Source user approves: an invite token is issued for this requester and the download starts.
            assertTrue(pair.engineA.approveDownloadRequest(request.requestId))
            assertTrue(pair.engineA.incomingDownloadRequests.value.isEmpty())
            val outcome = requestTask.await()
            assertTrue("unexpected $outcome", outcome is TransferOutcome.Completed)
            outcome as TransferOutcome.Completed
            assertEquals("private.bin", outcome.savedFileName)
            assertEquals(data.size.toLong(), outcome.bytes)
            assertArrayEquals(data, pair.storeB.committedBytes("private.bin"))
            assertEquals(1, source.openCount.get())
            assertEquals(1, source.closeCount.get())
            assertEquals(0, pair.storeB.activeCount())

            // The approved request stays queryable by the original requester only; its status no
            // longer appears in the source's pending prompt list.
            val status = httpGet("${pair.urlA}/api/v1/download-requests/${request.requestId}")
            val statusText = status.body().toString(Charsets.UTF_8)
            assertEquals("approved", jsonField(statusText, "status"))
            assertTrue(pair.engineA.incomingDownloadRequests.value.isEmpty())
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun rejectedRequestNeverOpensSourceAndReportsRejection() = runBlocking {
        val pair = startPair()
        try {
            val source = BytesSource("拒绝.bin", data = ByteArray(64_000) { 5 })
            val published = pair.engineA.publish(source)
            val waiting = AtomicBoolean(false)
            val requestTask = async {
                pair.engineB.downloadRemoteFileWithRequest(
                    pair.engineA.localDevice.deviceId,
                    published.fileId,
                    published.name,
                    published.sizeBytes
                ) { waiting.set(true) }
            }
            waitUntil(description = "source receives download request") {
                waiting.get() && pair.engineA.incomingDownloadRequests.value.size == 1
            }
            val request = pair.engineA.incomingDownloadRequests.value.single()
            assertTrue(pair.engineA.rejectDownloadRequest(request.requestId))
            val outcome = requestTask.await()
            assertTrue("unexpected $outcome", outcome is TransferOutcome.Failed)
            outcome as TransferOutcome.Failed
            assertEquals(UserMessages.DOWNLOAD_REQUEST_REJECTED, outcome.userMessage)
            assertEquals(0, source.openCount.get())
            assertEquals(0, pair.storeB.createdCount)
            val status = httpGet("${pair.urlA}/api/v1/download-requests/${request.requestId}")
            assertEquals("rejected", jsonField(status.body().toString(Charsets.UTF_8), "status"))
            // A rejected request cannot be approved later.
            assertFalse(pair.engineA.approveDownloadRequest(request.requestId))
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun pendingRequestExpiresWhenSourceDoesNotRespond() = runBlocking {
        val config = BackendConfig(offerTtlMillis = 300L, downloadRequestPollMillis = 20L)
        val pair = startPair(configA = config, configB = config)
        try {
            val source = BytesSource("过期.bin", data = ByteArray(128) { 9 })
            val published = pair.engineA.publish(source)
            val waiting = AtomicBoolean(false)
            val requestTask = async {
                pair.engineB.downloadRemoteFileWithRequest(
                    pair.engineA.localDevice.deviceId,
                    published.fileId,
                    published.name,
                    published.sizeBytes
                ) { waiting.set(true) }
            }
            waitUntil(description = "source receives download request") {
                waiting.get() && pair.engineA.incomingDownloadRequests.value.size == 1
            }
            val request = pair.engineA.incomingDownloadRequests.value.single()
            val outcome = requestTask.await()
            assertTrue("unexpected $outcome", outcome is TransferOutcome.Failed)
            assertEquals(UserMessages.DOWNLOAD_REQUEST_EXPIRED, (outcome as TransferOutcome.Failed).userMessage)
            assertEquals(0, source.openCount.get())
            waitUntil(description = "incoming request expires") {
                pair.engineA.incomingDownloadRequests.value.isEmpty()
            }
            assertFalse(pair.engineA.approveDownloadRequest(request.requestId))
            val status = httpGet("${pair.urlA}/api/v1/download-requests/${request.requestId}")
            assertEquals("expired", jsonField(status.body().toString(Charsets.UTF_8), "status"))
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun httpRequestValidationCorsBrowserPlainDownloadAndUnknownRequest() = runBlocking {
        val pair = startPair()
        try {
            val urlA = pair.urlA
            val data = ByteArray(20_000) { ((it * 13 + 2) and 0xFF).toByte() }
            val source = BytesSource("浏览器下载.bin", data = data, chunkSize = 4096)
            val published = pair.engineA.publish(source)
            val requestId = UUID.randomUUID().toString()

            // Cross-origin preflight for browser page requests to a peer device.
            val preflight = rawHttp.send(
                HttpRequest.newBuilder(URI.create("$urlA/api/v1/download-requests"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .header("Origin", "http://127.0.0.1:1")
                    .header("Access-Control-Request-Method", "POST")
                    .header("Access-Control-Request-Headers", "content-type")
                    .timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofByteArray()
            )
            assertEquals(204, preflight.statusCode())
            assertEquals("*", preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
            assertTrue(preflight.headers().firstValue("Access-Control-Allow-Headers").orElse("").contains("Content-Type"))

            // Requester identity validation and unknown-file rejection happen before any prompt.
            val bad = httpPost(
                "$urlA/api/v1/download-requests",
                downloadRequestJson("", pair.engineB.localDevice.deviceId, fileId = published.fileId)
            )
            assertEquals(400, bad.statusCode())
            assertEquals("INVALID_REQUEST", jsonField(bad.body().toString(Charsets.UTF_8), "code"))
            val missingFile = httpPost(
                "$urlA/api/v1/download-requests",
                downloadRequestJson(UUID.randomUUID().toString(), pair.engineB.localDevice.deviceId, fileId = UUID.randomUUID().toString())
            )
            assertEquals(404, missingFile.statusCode())
            assertEquals("FILE_NOT_FOUND", jsonField(missingFile.body().toString(Charsets.UTF_8), "code"))
            assertEquals("REQUEST_NOT_FOUND", jsonField(httpGet("$urlA/api/v1/download-requests/${UUID.randomUUID()}").body().toString(Charsets.UTF_8), "code"))

            // Create + approve, then use the token for both encrypted app-style and browser plaintext downloads.
            val created = httpPost("$urlA/api/v1/download-requests", downloadRequestJson(requestId, pair.engineB.localDevice.deviceId, fileId = published.fileId))
            assertEquals(200, created.statusCode())
            assertEquals("pending", jsonField(created.body().toString(Charsets.UTF_8), "status"))
            assertEquals(1, pair.engineA.incomingDownloadRequests.value.size)
            assertTrue(pair.engineA.approveDownloadRequest(requestId))
            val statusText = httpGet("$urlA/api/v1/download-requests/$requestId").body().toString(Charsets.UTF_8)
            assertEquals("approved", jsonField(statusText, "status"))
            val token = jsonField(statusText, "inviteToken")
            assertNotNull(token)
            assertTrue(token!!.length == 64)

            // App-style header download returns AES-CTR ciphertext of equal length.
            val encrypted = rawHttp.send(
                HttpRequest.newBuilder(URI.create("$urlA/api/v1/files/${published.fileId}/content"))
                    .header(Protocol.HEADER_INVITE, token)
                    .GET().timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofByteArray()
            )
            assertEquals(200, encrypted.statusCode())
            assertEquals(data.size, encrypted.body().size)
            assertFalse(encrypted.body().contentEquals(data))

            // Browser downloads with the same issued token in query and plain=1 get the plaintext.
            val plain = httpGet("$urlA/api/v1/files/${published.fileId}/content?invite=$token&plain=1")
            assertEquals(200, plain.statusCode())
            assertArrayEquals(data, plain.body())
            assertTrue(plain.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment;"))
            assertEquals(403, httpGet("$urlA/api/v1/files/${published.fileId}/content?plain=1").statusCode())
            assertEquals(403, httpGet("$urlA/api/v1/files/${published.fileId}/content?invite=${"c".repeat(64)}&plain=1").statusCode())

            // Browser device list includes the host and online nearby device with a base URL.
            val devices = httpGet("${pair.urlB}/api/v1/web/devices").body().toString(Charsets.UTF_8)
            assertTrue(devices, devices.contains("\"deviceId\":\"${pair.engineB.localDevice.deviceId}\""))
            assertTrue(devices, devices.contains("\"local\":true"))
            assertTrue(devices, devices.contains("\"deviceName\":\"PC-A\""))
            assertTrue(devices, devices.contains("\"baseUrl\":\"http://127.0.0.1:${pair.portA}\""))
        } finally {
            pair.shutdown()
        }
    }
}
