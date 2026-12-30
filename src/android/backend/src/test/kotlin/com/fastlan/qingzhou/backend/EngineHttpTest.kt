package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.DevicePlatform
import com.fastlan.qingzhou.backend.model.FileContentSource
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.DiscoveredDevice
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.TransferDirection
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.model.TransferPhase
import com.fastlan.qingzhou.backend.net.RemoteAccessPolicy
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.protocol.IsoTime
import com.fastlan.qingzhou.backend.protocol.UserMessages
import com.fastlan.qingzhou.backend.session.BackendConfig
import com.fastlan.qingzhou.backend.session.QingzhouEngine
import com.fastlan.qingzhou.backend.session.RemoteFilesOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EngineHttpTest {
    private class Pair(
        val a: EngineRig,
        val b: EngineRig,
        val storeA: MemoryReceiveStore,
        val storeB: MemoryReceiveStore
    ) {
        val engineA get() = a.engine
        val engineB get() = b.engine
        val portA get() = engineA.status.value.httpPort!!
        val portB get() = engineB.status.value.httpPort!!
        val urlA get() = "http://127.0.0.1:$portA"
        val urlB get() = "http://127.0.0.1:$portB"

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
        val storeA = MemoryReceiveStore()
        val storeB = MemoryReceiveStore()
        val a = buildEngine("PC-A", storeA, config = configA)
        val b = buildEngine("Phone-B", storeB, config = configB)
        a.engine.startForeground()
        b.engine.startForeground()
        assertEquals(ServiceState.ONLINE, a.engine.status.value.state)
        assertEquals(ServiceState.ONLINE, b.engine.status.value.state)
        connect(a, b)
        connect(b, a)
        return Pair(a, b, storeA, storeB)
    }

    private fun connect(observer: EngineRig, target: EngineRig) {
        observer.discovery.add(
            DiscoveredDevice(
                deviceId = target.engine.localDevice.deviceId,
                deviceName = target.engine.localDevice.deviceName,
                platform = target.engine.localDevice.platform,
                hostAddress = "127.0.0.1",
                httpPort = target.engine.status.value.httpPort!!,
                lastSeenEpochMillis = System.currentTimeMillis(),
                appVersion = target.engine.localDevice.appVersion
            )
        )
    }

    @Test
    fun deviceAndFilesEndpointsReturnOnlyPublicProtocolFields() = runBlocking {
        val pair = startPair()
        try {
            val payload = ByteArray(2048) { (it % 251).toByte() }
            val modifiedAt = 1_760_000_000_000L
            val source = BytesSource("../../docs/报告.pdf", data = payload, modifiedAtEpochMillis = modifiedAt)
            val info = pair.engineA.publishForTest(source)
            assertEquals("报告.pdf", info.name)

            val device = httpGet("${pair.urlA}/api/v1/device")
            assertEquals(200, device.statusCode())
            assertTrue(device.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))
            val deviceText = device.body().toString(Charsets.UTF_8)
            assertEquals("1", jsonField(deviceText, "protocolVersion"))
            assertEquals(pair.engineA.localDevice.deviceId, jsonField(deviceText, "deviceId"))
            assertEquals("PC-A", jsonField(deviceText, "deviceName"))
            assertEquals("android", jsonField(deviceText, "platform"))
            assertEquals("0.1.7", jsonField(deviceText, "appVersion"))
            assertFalse(deviceText.contains("httpPort"))
            assertFalse(deviceText.contains("content://"))

            val files = httpGet("${pair.urlA}/api/v1/files")
            assertEquals(200, files.statusCode())
            val filesText = files.body().toString(Charsets.UTF_8)
            assertTrue(filesText.startsWith("{\"files\":["))
            assertTrue(filesText.contains("\"fileId\":\"${source.fileId}\""))
            assertTrue(filesText.contains("\"name\":\"报告.pdf\""))
            assertTrue(filesText.contains("\"size\":2048"))
            val modified = jsonField(filesText, "modifiedAt")
            assertEquals(IsoTime.format(modifiedAt), modified)
            assertTrue(modified!!.endsWith("Z"))
            assertFalse(filesText.contains("content://"))
            assertFalse(filesText.contains("sourceUri"))
            assertFalse(filesText.contains("docs"))

            // Publishing never opens the source.
            assertEquals(0, source.openCount.get())

            // Unknown file -> 404 FILE_NOT_FOUND in the unified envelope.
            val missing = httpGet("${pair.urlA}/api/v1/files/does-not-exist/content")
            assertEquals(404, missing.statusCode())
            assertTrue(missing.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))
            val missingText = missing.body().toString(Charsets.UTF_8)
            assertEquals("FILE_NOT_FOUND", jsonField(missingText, "code"))
            assertEquals("文件不可用，请确认原文件仍存在", jsonField(missingText, "message"))
            assertFalse(missingText.contains("does-not-exist"))

            // Unknown route also answers JSON, never HTML or a stack trace.
            val unknown = httpGet("${pair.urlA}/api/v1/not-a-real-endpoint")
            assertEquals(404, unknown.statusCode())
            val unknownText = unknown.body().toString(Charsets.UTF_8)
            assertEquals("FILE_NOT_FOUND", jsonField(unknownText, "code"))
            assertFalse(unknownText.contains("Exception"))

            // Removing only drops the in-memory registration.
            assertTrue(pair.engineA.unpublish(source.fileId))
            assertFalse(pair.engineA.unpublish(source.fileId))
            val afterRemove = httpGet("${pair.urlA}/api/v1/files")
            assertEquals("{\"files\":[]}", afterRemove.body().toString(Charsets.UTF_8))
            val gone = httpGet("${pair.urlA}/api/v1/files/${source.fileId}/content")
            assertEquals(404, gone.statusCode())
            assertEquals("FILE_NOT_FOUND", jsonField(gone.body().toString(Charsets.UTF_8), "code"))
            assertEquals(0, source.openCount.get())
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun contentIsRawStreamWithExactHeadersAndFreshStreamPerRequest() = runBlocking {
        val pair = startPair()
        try {
            val data = ByteArray(700_000) { ((it * 7 + 3) and 0xFF).toByte() }
            val source = BytesSource("video.bin", data = data, chunkSize = 100_000)
            pair.engineA.publishForTest(source)

            // Listing must not open the file.
            assertEquals(200, httpGet("${pair.urlA}/api/v1/files").statusCode())
            assertEquals(0, source.openCount.get())

            val response = httpGet("${pair.urlA}/api/v1/files/${source.fileId}/content")
            assertEquals(200, response.statusCode())
            assertArrayEquals(data, response.body())
            assertEquals("application/octet-stream", response.headers().firstValue("Content-Type").orElse(""))
            assertEquals("identity", response.headers().firstValue("Content-Encoding").orElse(""))
            assertEquals(data.size.toString(), response.headers().firstValue("Content-Length").orElse(""))
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""))
            assertEquals(1, source.openCount.get())
            assertEquals(1, source.closeCount.get())

            // A second request opens a new stream and returns identical bytes.
            val second = httpGet("${pair.urlA}/api/v1/files/${source.fileId}/content")
            assertEquals(200, second.statusCode())
            assertArrayEquals(data, second.body())
            assertEquals(2, source.openCount.get())
            assertEquals(2, source.closeCount.get())
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun unknownLengthUsesChunkedEncodingAndNullMetadataIsListedExplicitly() = runBlocking {
        val pair = startPair()
        try {
            val data = ByteArray(300_000) { (it % 200).toByte() }
            val source = BytesSource(
                name = "stream.bin",
                data = data,
                sizeBytes = null,
                modifiedAtEpochMillis = null,
                declaredLength = null
            )
            pair.engineA.publishForTest(source)

            val listing = httpGet("${pair.urlA}/api/v1/files").body().toString(Charsets.UTF_8)
            assertTrue(listing, listing.contains("\"size\":null"))
            assertTrue(listing, listing.contains("\"modifiedAt\":null"))

            val response = httpGet("${pair.urlA}/api/v1/files/${source.fileId}/content")
            assertEquals(200, response.statusCode())
            assertArrayEquals(data, response.body())
            assertTrue("no Content-Length for unknown size", response.headers().firstValue("Content-Length").isEmpty)
            assertEquals("chunked", response.headers().firstValue("Transfer-Encoding").orElse("").lowercase())
            assertEquals("application/octet-stream", response.headers().firstValue("Content-Type").orElse(""))
            assertEquals("identity", response.headers().firstValue("Content-Encoding").orElse(""))
            assertEquals(1, source.closeCount.get())
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun unreadableSourceGivesSourceUnreadableErrorWithoutOpeningTwice() = runBlocking {
        val pair = startPair()
        try {
            val broken = BytesSource("missing.pdf", data = ByteArray(10), failOpen = true)
            pair.engineA.publishForTest(broken)
            val response = httpGet("${pair.urlA}/api/v1/files/${broken.fileId}/content")
            assertEquals(500, response.statusCode())
            assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))
            val text = response.body().toString(Charsets.UTF_8)
            assertEquals("SOURCE_UNREADABLE", jsonField(text, "code"))
            assertEquals("文件不可用，请确认原文件仍存在", jsonField(text, "message"))
            assertFalse(text.contains("missing.pdf"))
            assertEquals(1, broken.openCount.get())
            // File stays listed; the error is about readability, not registration.
            assertTrue(pair.engineA.publishedFiles.value.any { it.fileId == broken.fileId })
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun midStreamReadFailureAbortsResponseAndReleasesPairForNextTransfer() = runBlocking {
        val pair = startPair()
        try {
            val failing = BytesSource(
                name = "broken.bin",
                data = ByteArray(600_000) { 5 },
                failReadAfter = 300_000,
                chunkSize = 64 * 1024
            )
            pair.engineA.publishForTest(failing)
            val failed = try {
                httpGet("${pair.urlA}/api/v1/files/${failing.fileId}/content")
                false
            } catch (_: IOException) {
                true
            }
            assertTrue("client must observe an incomplete response", failed)
            waitUntil(description = "source closed after failed upload") {
                failing.lastInputClosed && pair.engineA.transfers.value.none { it.isActive }
            }
            val terminal = pair.engineA.transfers.value.last()
            assertEquals(TransferPhase.FAILED, terminal.phase)
            assertEquals(TransferDirection.SEND, terminal.direction)
            assertEquals(ErrorCode.INTERNAL_ERROR, terminal.errorCode)

            // Pair lock was released: a healthy file can be served immediately afterwards.
            val healthy = BytesSource("ok.bin", data = ByteArray(1234) { 9 })
            pair.engineA.publishForTest(healthy)
            val ok = httpGet("${pair.urlA}/api/v1/files/${healthy.fileId}/content")
            assertEquals(200, ok.statusCode())
            assertEquals(1234, ok.body().size)
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun slowUploadBlocksSamePairWithJsonErrorAndCancellationClosesSource() = runBlocking {
        val pair = startPair()
        try {
            val release = CountDownLatch(1)
            val slowData = ByteArray(2 * 1024 * 1024) { ((it * 13) and 0xFF).toByte() }
            val slow = BytesSource(
                name = "slow.bin",
                data = slowData,
                chunkSize = 32 * 1024,
                holdAfterBytes = 64 * 1024,
                holdLatch = release
            )
            pair.engineA.publishForTest(slow)

            val firstFuture = rawHttp.sendAsync(
                HttpRequest.newBuilder(java.net.URI.create("${pair.urlA}/api/v1/files/${slow.fileId}/content"))
                    .GET().timeout(java.time.Duration.ofSeconds(15)).build(),
                HttpResponse.BodyHandlers.ofInputStream()
            )
            waitUntil(description = "upload blocks in the middle") {
                slow.bytesRead.get() >= 64 * 1024 && pair.engineA.transfers.value.any { it.isActive && it.direction == TransferDirection.SEND }
            }

            // Second request from the same host while the pair is busy -> 409 JSON.
            val busy = httpGet("${pair.urlA}/api/v1/files/${slow.fileId}/content")
            assertEquals(409, busy.statusCode())
            assertEquals("TRANSFER_IN_PROGRESS", jsonField(busy.body().toString(Charsets.UTF_8), "code"))
            assertTrue(busy.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))

            // Let the upload finish; response bytes must be complete.
            release.countDown()
            val response = firstFuture.get(10, TimeUnit.SECONDS)
            assertEquals(200, response.statusCode())
            val bytes = response.body().use { it.readBytes() }
            assertArrayEquals(slowData, bytes)
            waitUntil(description = "upload completes") { pair.engineA.transfers.value.none { it.isActive } }
            assertTrue(slow.lastInputClosed)

            // Now cancel a held upload: source is closed and the response is aborted.
            val release2 = CountDownLatch(1)
            val cancelSource = BytesSource(
                name = "cancel.bin",
                data = ByteArray(4 * 1024 * 1024) { 7 },
                chunkSize = 32 * 1024,
                holdAfterBytes = 64 * 1024,
                holdLatch = release2
            )
            val cancelId = cancelSource.fileId
            pair.engineA.publishForTest(cancelSource)
            val cancelFuture = rawHttp.sendAsync(
                HttpRequest.newBuilder(java.net.URI.create("${pair.urlA}/api/v1/files/$cancelId/content"))
                    .GET().timeout(java.time.Duration.ofSeconds(15)).build(),
                HttpResponse.BodyHandlers.ofInputStream()
            )
            waitUntil(description = "cancellable upload active") {
                cancelSource.bytesRead.get() >= 64 * 1024 && pair.engineA.transfers.value.any { it.isActive && it.fileName == "cancel.bin" }
            }
            val uploadId = pair.engineA.transfers.value.first { it.isActive && it.direction == TransferDirection.SEND }.transferId
            assertTrue(pair.engineA.cancelTransfer(uploadId))
            waitUntil(description = "cancel closes source") { cancelSource.lastInputClosed && pair.engineA.transfers.value.none { it.isActive } }
            assertEquals(TransferPhase.CANCELLED, pair.engineA.transfers.value.last().phase)
            val cancelledResponse = runCatching { cancelFuture.get(5, TimeUnit.SECONDS) }.getOrNull()
            if (cancelledResponse != null) {
                val readFailed = try {
                    cancelledResponse.body().use { it.readBytes() }
                    false
                } catch (_: IOException) {
                    true
                }
                assertTrue("cancelled response must not complete normally", readFailed || cancelledResponse.statusCode() != 200)
            }
            // A fresh transfer from the same host is accepted after cancellation.
            val healthy = BytesSource("after-cancel.bin", data = ByteArray(64) { 1 })
            pair.engineA.publishForTest(healthy)
            assertEquals(200, httpGet("${pair.urlA}/api/v1/files/${healthy.fileId}/content").statusCode())
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun addressOutsideLanSubnetGetsLanAccessDeniedJson() = runBlocking {
        val store = MemoryReceiveStore()
        val discovery = FakeDiscovery()
        val denyAll = RemoteAccessPolicy { false }
        val engine = QingzhouEngine(
            localDevice = LocalDevice(UUID.randomUUID().toString(), "Denied", DevicePlatform.ANDROID),
            receiveStore = store,
            networkEnvironment = loopbackEnvironment(),
            config = BackendConfig(),
            discovery = discovery,
            accessPolicyOverride = denyAll
        )
        engine.startForeground()
        try {
            val source = BytesSource("file.txt", data = ByteArray(100) { 1 })
            engine.publishForTest(source)
            val port = engine.status.value.httpPort!!
            for (url in listOf(
                "http://127.0.0.1:$port/api/v1/device",
                "http://127.0.0.1:$port/api/v1/files",
                "http://127.0.0.1:$port/api/v1/files/${source.fileId}/content"
            )) {
                val response = httpGet(url)
                assertEquals(403, response.statusCode())
                val text = response.body().toString(Charsets.UTF_8)
                assertEquals("LAN_ACCESS_DENIED", jsonField(text, "code"))
                assertEquals("仅允许同一局域网设备访问", jsonField(text, "message"))
            }
            val offer = httpPost(
                "http://127.0.0.1:$port/api/v1/offers",
                offerJson(sourceDeviceId = "some-device", sourceHttpPort = 1000)
            )
            assertEquals(403, offer.statusCode())
            assertEquals("LAN_ACCESS_DENIED", jsonField(offer.body().toString(Charsets.UTF_8), "code"))
            assertEquals(0, source.openCount.get())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun remoteListDownloadHandlesConflictsAndReportsProgress() = runBlocking {
        val pair = startPair()
        try {
            val data = ByteArray(500_000) { ((it * 3) and 0xFF).toByte() }
            val source = BytesSource("报告.pdf", data = data, chunkSize = 64 * 1024)
            val published = pair.engineA.publishForTest(source)
            assertTrue(pair.engineB.publishForTest(BytesSource("local.txt", data = ByteArray(5))).name == "local.txt")
            pair.storeB.existingNames += "报告.pdf"

            val listed = pair.engineB.listRemoteFiles(pair.engineA.localDevice.deviceId)
            assertTrue(listed is RemoteFilesOutcome.Success)
            val remote = (listed as RemoteFilesOutcome.Success).files.single()
            assertEquals(published.fileId, remote.fileId)
            assertEquals("报告.pdf", remote.name)
            assertEquals(data.size.toLong(), remote.sizeBytes)

            val outcome = pair.engineB.downloadRemoteFile(
                pair.engineA.localDevice.deviceId,
                remote.fileId,
                remote.name,
                remote.sizeBytes
            )
            assertTrue("unexpected outcome $outcome", outcome is TransferOutcome.Completed)
            outcome as TransferOutcome.Completed
            assertEquals("报告 (1).pdf", outcome.savedFileName)
            assertEquals(data.size.toLong(), outcome.bytes)
            assertArrayEquals(data, pair.storeB.committedBytes("报告 (1).pdf"))
            assertTrue(pair.storeB.existingNames.contains("报告.pdf"))
            assertEquals(1, pair.storeB.committedCount())
            assertEquals(0, pair.storeB.activeCount())
            assertEquals(1, pair.storeB.createdCount)

            val snapshot = pair.engineB.transfers.value.last()
            assertEquals(TransferPhase.COMPLETED, snapshot.phase)
            assertEquals(TransferDirection.RECEIVE, snapshot.direction)
            assertEquals("报告 (1).pdf", snapshot.savedFileName)
            assertEquals(data.size.toLong(), snapshot.bytesTransferred)
            assertEquals(data.size.toLong(), snapshot.totalBytes)
            assertNotNull(snapshot.finishedAtEpochMillis)
            assertEquals("PC-A", snapshot.peerDeviceName)
            assertFalse(snapshot.isActive)

            val uploadSnapshot = pair.engineA.transfers.value.last()
            assertEquals(TransferPhase.COMPLETED, uploadSnapshot.phase)
            assertEquals(TransferDirection.SEND, uploadSnapshot.direction)
            assertEquals(data.size.toLong(), uploadSnapshot.bytesTransferred)
            assertEquals(1, source.openCount.get())
            assertEquals(1, source.closeCount.get())

            // Second download of the same name gets the next free suffix.
            val second = pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, remote.fileId, remote.name, remote.sizeBytes)
            assertTrue(second is TransferOutcome.Completed)
            assertEquals("报告 (2).pdf", (second as TransferOutcome.Completed).savedFileName)
            assertEquals(2, pair.storeB.committedCount())

            // 404 before any payload is created.
            val ghost = pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, UUID.randomUUID().toString(), "ghost.bin", null)
            assertTrue(ghost is TransferOutcome.Failed)
            ghost as TransferOutcome.Failed
            assertEquals(ErrorCode.FILE_NOT_FOUND, ghost.errorCode)
            assertEquals(UserMessages.SOURCE_UNAVAILABLE, ghost.userMessage)
            assertEquals(2, pair.storeB.createdCount)
            assertEquals(0, pair.storeB.activeCount())
            assertEquals(TransferPhase.FAILED, pair.engineB.transfers.value.last().phase)

            // Unknown device fails fast without touching the store.
            val offline = pair.engineB.downloadRemoteFile(UUID.randomUUID().toString(), "x", "x.bin", 1)
            assertTrue(offline is TransferOutcome.Failed)
            assertEquals(ErrorCode.DEVICE_OFFLINE, (offline as TransferOutcome.Failed).errorCode)
            assertEquals(UserMessages.PEER_OFFLINE, offline.userMessage)

            // Empty listing after sender removes the file.
            pair.engineA.unpublish(published.fileId)
            val empty = pair.engineB.listRemoteFiles(pair.engineA.localDevice.deviceId)
            assertTrue((empty as RemoteFilesOutcome.Success).files.isEmpty())
            val offlineList = pair.engineB.listRemoteFiles("missing-device")
            assertTrue(offlineList is RemoteFilesOutcome.Failed)
            assertEquals(UserMessages.PEER_OFFLINE, (offlineList as RemoteFilesOutcome.Failed).userMessage)
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun failedDownloadWriteAbortsAndDeletesOnlyPendingPayload() = runBlocking {
        val pair = startPair()
        try {
            val source = BytesSource("big.dat", data = ByteArray(1_000_000) { 3 }, chunkSize = 64 * 1024)
            pair.engineA.publishForTest(source)
            pair.storeB.failAfterBytes = 200_000

            val outcome = pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, source.fileId, source.name, source.sizeBytes)
            assertTrue("unexpected $outcome", outcome is TransferOutcome.Failed)
            outcome as TransferOutcome.Failed
            assertEquals(ErrorCode.DESTINATION_UNAVAILABLE, outcome.errorCode)
            assertEquals(UserMessages.DESTINATION_UNAVAILABLE, outcome.userMessage)
            assertEquals(0, pair.storeB.committedCount())
            assertEquals(0, pair.storeB.activeCount())
            val pending = pair.storeB.created.single()
            assertEquals(MemoryReceiveStore.State.ABORTED, pending.state)
            val snapshot = pair.engineB.transfers.value.last()
            assertEquals(TransferPhase.FAILED, snapshot.phase)
            assertEquals(ErrorCode.DESTINATION_UNAVAILABLE, snapshot.errorCode)

            // Pair is free again and a later download succeeds.
            pair.storeB.failAfterBytes = null
            val retry = pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, source.fileId, source.name, source.sizeBytes)
            assertTrue("unexpected $retry", retry is TransferOutcome.Completed)
            assertEquals(1, pair.storeB.committedCount())

            // Storage unavailable when creating the pending payload.
            pair.storeB.failCreate = true
            val noStore = pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, source.fileId, source.name, source.sizeBytes)
            assertTrue(noStore is TransferOutcome.Failed)
            assertEquals(ErrorCode.DESTINATION_UNAVAILABLE, (noStore as TransferOutcome.Failed).errorCode)
            pair.storeB.failCreate = false

            // Commit failure also cleans up the pending payload.
            pair.storeB.failCommit = true
            val commitFail = pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, source.fileId, source.name, source.sizeBytes)
            assertTrue(commitFail is TransferOutcome.Failed)
            assertEquals(ErrorCode.DESTINATION_UNAVAILABLE, (commitFail as TransferOutcome.Failed).errorCode)
            assertEquals(0, pair.storeB.activeCount())
            pair.storeB.failCommit = false
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun cancellingDownloadDeletesPendingAndAbortsUpload() = runBlocking {
        val pair = startPair()
        try {
            val source = BytesSource(
                name = "slow-download.bin",
                repeatedByte = 0x5A,
                totalSize = 16L * 1024 * 1024,
                chunkSize = 64 * 1024,
                chunkDelayMillis = 1
            )
            pair.engineA.publishForTest(source)
            pair.storeB.gateWrites = CompletableDeferred()

            val deferred = async(Dispatchers.Default) {
                pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, source.fileId, source.name, source.sizeBytes)
            }
            waitUntil(description = "download starts writing") { pair.storeB.created.isNotEmpty() && pair.storeB.created.first().writeCalls >= 1 }
            val active = pair.engineB.transfers.value.first { it.isActive }
            assertEquals(TransferDirection.RECEIVE, active.direction)
            assertNotNull(active.totalBytes)

            assertTrue(pair.engineB.cancelTransfer(active.transferId))
            val outcome = withTimeout(5_000) { deferred.await() }
            assertTrue("unexpected $outcome", outcome is TransferOutcome.Cancelled)
            assertEquals(active.transferId, (outcome as TransferOutcome.Cancelled).transferId)
            assertEquals(MemoryReceiveStore.State.ABORTED, pair.storeB.created.single().state)
            assertEquals(0, pair.storeB.activeCount())
            assertEquals(0, pair.storeB.committedCount())
            assertEquals(TransferPhase.CANCELLED, pair.engineB.transfers.value.last().phase)
            assertEquals(UserMessages.TRANSFER_CANCELLED, pair.engineB.transfers.value.last().userMessage)
            assertFalse(pair.engineB.cancelTransfer(active.transferId))

            waitUntil(8_000, "sender notices disconnect and closes source") {
                source.lastInputClosed && pair.engineA.transfers.value.none { it.isActive }
            }
            // The sender observed a broken connection rather than a local cancellation.
            val senderTerminal = pair.engineA.transfers.value.last()
            assertEquals(TransferPhase.FAILED, senderTerminal.phase)
            assertEquals(ErrorCode.INTERNAL_ERROR, senderTerminal.errorCode)
            assertEquals(UserMessages.UPLOAD_INTERRUPTED, senderTerminal.userMessage)

            // Sender pair lock released and receiver works again.
            pair.storeB.gateWrites = null
            val healthy = BytesSource("small.txt", data = ByteArray(1000) { 8 })
            pair.engineA.publishForTest(healthy)
            val retry = pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, healthy.fileId, healthy.name, healthy.sizeBytes)
            assertTrue("unexpected $retry", retry is TransferOutcome.Completed)
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun backgroundStopsServerCancelsTransferAndRestartsCleanly() = runBlocking {
        val pair = startPair()
        try {
            pair.storeB.cleanupResult = 2
            // cleanup ran once at first foreground start (the rig's stores were created with result 0,
            // so assert on a fresh engine instead below). Here verify it does not run on stop.
            val cleanupCallsAfterStart = pair.storeB.cleanupCalls

            val source = BytesSource(
                name = "moving.bin",
                repeatedByte = 0x33,
                totalSize = 32L * 1024 * 1024,
                chunkSize = 64 * 1024,
                chunkDelayMillis = 1
            )
            val published = pair.engineA.publishForTest(source)
            pair.storeB.gateWrites = CompletableDeferred()
            val deferred = async(Dispatchers.Default) {
                pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, published.fileId, published.name, published.sizeBytes)
            }
            waitUntil(description = "download writing") { pair.storeB.created.isNotEmpty() && pair.storeB.created.first().writeCalls >= 1 }

            val urlBWhileOnline = pair.urlB
            // Register an incoming offer on B before going to background.
            val offerResp = httpPost(
                "$urlBWhileOnline/api/v1/offers",
                offerJson(
                    sourceDeviceId = pair.engineA.localDevice.deviceId,
                    sourceDeviceName = "PC-A",
                    fileId = published.fileId,
                    fileName = published.name,
                    fileSize = published.sizeBytes,
                    sourceHttpPort = pair.portA
                )
            )
            assertEquals(200, offerResp.statusCode())
            assertEquals(1, pair.engineB.incomingOffers.value.size)

            pair.engineB.stopToBackground()
            val outcome = withTimeout(5_000) { deferred.await() }
            assertTrue("unexpected $outcome", outcome is TransferOutcome.Cancelled)
            assertEquals(ServiceState.OFFLINE, pair.engineB.status.value.state)
            assertEquals(null, pair.engineB.status.value.httpPort)
            assertTrue(pair.engineB.nearbyDevices.value.isEmpty())
            assertEquals(0, pair.engineB.incomingOffers.value.size)
            assertEquals(MemoryReceiveStore.State.ABORTED, pair.storeB.created.single().state)
            assertEquals(0, pair.storeB.activeCount())
            assertEquals(cleanupCallsAfterStart, pair.storeB.cleanupCalls)

            // B's HTTP server no longer accepts anything.
            val refused = try {
                httpGet("$urlBWhileOnline/api/v1/device")
                false
            } catch (_: ConnectException) {
                true
            } catch (_: IOException) {
                true
            }
            assertTrue("server must be stopped in background", refused)

            waitUntil(8_000, "sender aborted upload") { source.lastInputClosed && pair.engineA.transfers.value.none { it.isActive } }
            assertEquals(TransferPhase.FAILED, pair.engineA.transfers.value.last().phase)
            assertEquals(UserMessages.UPLOAD_INTERRUPTED, pair.engineA.transfers.value.last().userMessage)

            // Returning to foreground starts a fresh server and re-discovers devices.
            pair.engineB.startForeground()
            assertEquals(ServiceState.ONLINE, pair.engineB.status.value.state)
            assertNotNull(pair.engineB.status.value.httpPort)
            assertEquals(cleanupCallsAfterStart, pair.storeB.cleanupCalls)
            connect(pair.a, pair.b)
            connect(pair.b, pair.a)
            pair.storeB.gateWrites = null

            // Old offerId is remembered as expired: duplicate protection survives background.
            val oldOfferId = UUID.randomUUID().toString()
            // First ensure the expired offer is remembered: it was random, so issue a new offer then stop/start.
            val freshOfferId = UUID.randomUUID().toString()
            val body = offerJson(
                offerId = freshOfferId,
                sourceDeviceId = pair.engineA.localDevice.deviceId,
                fileId = published.fileId,
                fileName = published.name,
                fileSize = published.sizeBytes,
                sourceHttpPort = pair.portA
            )
            assertEquals(200, httpPost("${pair.urlB}/api/v1/offers", body).statusCode())
            pair.engineB.stopToBackground()
            pair.engineB.startForeground()
            connect(pair.a, pair.b)
            connect(pair.b, pair.a)
            val duplicate = httpPost("${pair.urlB}/api/v1/offers", body)
            assertEquals(409, duplicate.statusCode())
            assertEquals("DUPLICATE_OFFER", jsonField(duplicate.body().toString(Charsets.UTF_8), "code"))
            assertNotNull(oldOfferId)

            val healthy = BytesSource("fresh.txt", data = ByteArray(2048) { 4 })
            val fresh = pair.engineA.publishForTest(healthy)
            val retry = pair.engineB.downloadRemoteFile(pair.engineA.localDevice.deviceId, fresh.fileId, fresh.name, fresh.sizeBytes)
            assertTrue("unexpected $retry", retry is TransferOutcome.Completed)
            assertEquals(1, pair.storeB.committedCount())
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun startupRunsOrphanCleanupOnceAndReportsNetworkOrDiscoveryFailures() = runBlocking {
        // Network unavailable.
        val noNetworkStore = MemoryReceiveStore().apply { cleanupResult = 5 }
        val noNet = QingzhouEngine(
            localDevice = LocalDevice(UUID.randomUUID().toString(), "NoNet", DevicePlatform.ANDROID),
            receiveStore = noNetworkStore,
            networkEnvironment = { emptyList() },
            discovery = FakeDiscovery()
        )
        noNet.startForeground()
        assertEquals(ServiceState.UNAVAILABLE, noNet.status.value.state)
        assertEquals(UserMessages.NO_LAN_NETWORK, noNet.status.value.message)
        assertNull(noNet.status.value.httpPort)
        assertEquals(1, noNetworkStore.cleanupCalls)
        noNet.shutdown()

        // Discovery cannot bind.
        val store = MemoryReceiveStore().apply { cleanupResult = 3 }
        val discovery = FakeDiscovery().apply { failOnStart = java.net.BindException("simulated") }
        val clock = MutableClock()
        val engine = QingzhouEngine(
            localDevice = LocalDevice(UUID.randomUUID().toString(), "BindFail", DevicePlatform.ANDROID),
            receiveStore = store,
            networkEnvironment = loopbackEnvironment(),
            config = BackendConfig(),
            clock = { clock.now },
            discovery = discovery
        )
        try {
            engine.startForeground()
            assertEquals(ServiceState.UNAVAILABLE, engine.status.value.state)
            assertEquals(UserMessages.DISCOVERY_START_FAILED, engine.status.value.message)
            assertEquals(1, store.cleanupCalls)
            assertFalse(discovery.started)

            discovery.failOnStart = null
            engine.startForeground()
            assertEquals(ServiceState.ONLINE, engine.status.value.state)
            assertEquals(1, store.cleanupCalls) // once per process, not per foreground transition
            val port = engine.status.value.httpPort!!
            assertEquals(200, httpGet("http://127.0.0.1:$port/api/v1/device").statusCode())
            assertTrue(discovery.started)

            engine.stopToBackground()
            engine.startForeground()
            assertEquals(1, store.cleanupCalls)
            assertEquals(200, httpGet("http://127.0.0.1:${engine.status.value.httpPort!!}/api/v1/device").statusCode())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun backendConfigRejectsUnsafeSettings() {
        val badBuffer = runCatching { BackendConfig(transferBufferBytes = 1024) }.exceptionOrNull()
        assertTrue(badBuffer is IllegalArgumentException)
        val badInterval = runCatching { BackendConfig(progressIntervalMillis = 100) }.exceptionOrNull()
        assertTrue(badInterval is IllegalArgumentException)
        val badTtl = runCatching { BackendConfig(offerTtlMillis = 600_000, maxOfferLifetimeMillis = 60_000) }.exceptionOrNull()
        assertTrue(badTtl is IllegalArgumentException)
        val ok = BackendConfig()
        assertEquals(1024 * 1024, ok.transferBufferBytes)
        assertEquals(250L, ok.progressIntervalMillis)
    }

    private fun QingzhouEngine.publishForTest(source: FileContentSource) =
        publish(source, FileVisibility.PUBLIC)
}
