package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.DevicePlatform
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.net.RemoteAccessPolicy
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.session.BackendConfig
import com.fastlan.qingzhou.backend.session.QingzhouEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import java.time.Duration
import java.util.UUID

class BrowserUploadTest {
    private fun encodeName(name: String): String =
        URLEncoder.encode(name, Charsets.UTF_8.name()).replace("+", "%20")

    private fun upload(
        url: String,
        body: ByteArray,
        fileNameHeader: String? = encodeName("上传文件.bin"),
        contentType: String = "application/octet-stream",
        chunked: Boolean = false
    ): HttpResponse<ByteArray> {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", contentType)
        if (fileNameHeader != null) builder.header("X-File-Name", fileNameHeader)
        val publisher = if (chunked) {
            HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(body) }
        } else {
            HttpRequest.BodyPublishers.ofByteArray(body)
        }
        builder.POST(publisher)
        return rawHttp.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private suspend fun shutdown(rig: EngineRig) {
        runCatching { rig.engine.stopToBackground() }
        runCatching { rig.engine.shutdown() }
    }

    @Test
    fun uploadedFileStreamsIntoPublicStoreAndJoinsPublicChannel() = runBlocking {
        val receiveStore = MemoryReceiveStore()
        val store = MemoryReceiveStore()
        val rig = buildEngine("Phone-A", receiveStore, publicUploadStore = store)
        rig.engine.startForeground()
        try {
            val port = rig.engine.status.value.httpPort!!
            val url = "http://127.0.0.1:$port"
            val data = ByteArray(180_000) { ((it * 7 + 3) and 0xFF).toByte() }
            val response = upload("$url/api/v1/public/files", data, encodeName("网页上传 报告.pdf"))
            assertEquals(201, response.statusCode())
            val json = response.body().toString(Charsets.UTF_8)
            val fileId = jsonField(json, "fileId")
            assertNotNull(fileId)
            assertEquals("网页上传 报告.pdf", jsonField(json, "name"))
            assertEquals(data.size.toString(), jsonField(json, "size"))

            // Exactly one pending payload was created in the public upload store, committed and
            // never left dangling; the user's Downloads receive store stayed untouched.
            assertEquals(1, store.createdCount)
            assertEquals(1, store.committedCount())
            assertEquals(0, store.activeCount())
            assertArrayEquals(data, store.committedBytes("网页上传 报告.pdf"))
            assertEquals(0, receiveStore.createdCount)

            // Public uploads are public-channel only: never in the published list and not served by
            // the regular files endpoint.
            assertTrue(rig.engine.publishedFiles.value.isEmpty())
            val uploaded = rig.engine.publicUploads.value.single()
            assertEquals(fileId, uploaded.fileId)
            assertEquals(FileVisibility.PUBLIC, uploaded.visibility)
            assertEquals("{\"files\":[]}", httpGet("$url/api/v1/files").body().toString(Charsets.UTF_8))
            assertEquals(404, httpGet("$url/api/v1/files/$fileId/content").statusCode())
            val listing = httpGet("$url/api/v1/public/files").body().toString(Charsets.UTF_8)
            assertTrue(listing, listing.contains("\"fileId\":\"$fileId\""))
            assertTrue(listing, listing.contains("\"name\":\"网页上传 报告.pdf\""))
            assertTrue(listing, listing.contains("\"size\":${data.size}"))

            // Downloading the uploaded file serves the exact bytes and browser-friendly headers.
            val download = httpGet("$url/api/v1/public/files/$fileId/content")
            assertEquals(200, download.statusCode())
            assertArrayEquals(data, download.body())
            assertEquals("application/octet-stream", download.headers().firstValue("Content-Type").orElse(""))
            val disposition = download.headers().firstValue("Content-Disposition").orElse("")
            assertTrue(disposition, disposition.contains("filename*=UTF-8''"))
            assertTrue(disposition, disposition.contains("%E7%BD%91%E9%A1%B5%E4%B8%8A%E4%BC%A0%20%E6%8A%A5%E5%91%8A.pdf"))

            // A second upload with the same name gets a conflict-resolved name and stays browsable.
            val second = ByteArray(2048) { 9 }
            val again = upload("$url/api/v1/public/files", second, encodeName("网页上传 报告.pdf"))
            assertEquals(201, again.statusCode())
            val secondJson = again.body().toString(Charsets.UTF_8)
            assertEquals("网页上传 报告 (1).pdf", jsonField(secondJson, "name"))
            val secondId = jsonField(secondJson, "fileId")
            assertNotNull(secondId)
            val secondDownload = httpGet("$url/api/v1/public/files/$secondId/content")
            assertEquals(200, secondDownload.statusCode())
            assertArrayEquals(second, secondDownload.body())
            assertEquals(2, rig.engine.publicUploads.value.size)

            // Zero-byte files are accepted and remain downloadable.
            val zero = upload("$url/api/v1/public/files", ByteArray(0), encodeName("空文件.txt"))
            assertEquals(201, zero.statusCode())
            val zeroId = jsonField(zero.body().toString(Charsets.UTF_8), "fileId")!!
            val zeroDownload = httpGet("$url/api/v1/public/files/$zeroId/content")
            assertEquals(200, zeroDownload.statusCode())
            assertEquals(0, zeroDownload.body().size)
            assertEquals(3, rig.engine.publicUploads.value.size)

            // Downloading a public upload into the normal receive directory creates the user copy;
            // the public-channel entry stays available afterwards.
            val saved = rig.engine.downloadPublicUploadToReceive(fileId!!)
            assertTrue(saved is TransferOutcome.Completed)
            saved as TransferOutcome.Completed
            assertEquals("网页上传 报告.pdf", saved.savedFileName)
            assertEquals(data.size.toLong(), saved.bytes)
            assertEquals(1, receiveStore.createdCount)
            assertEquals(1, receiveStore.committedCount())
            assertArrayEquals(data, receiveStore.committedBytes("网页上传 报告.pdf"))
            assertTrue(rig.engine.publicUploads.value.any { it.fileId == fileId })
        } finally {
            shutdown(rig)
        }
    }

    @Test
    fun uploadValidatesMediaTypeHeadersAndHasNoSizeLimit() = runBlocking {
        val receiveStore = MemoryReceiveStore()
        val store = MemoryReceiveStore()
        val rig = buildEngine("Phone-A", receiveStore, publicUploadStore = store)
        rig.engine.startForeground()
        try {
            val port = rig.engine.status.value.httpPort!!
            val url = "http://127.0.0.1:$port/api/v1/public/files"

            val wrongType = upload(url, ByteArray(10), encodeName("a.txt"), contentType = "application/json")
            assertEquals(415, wrongType.statusCode())
            assertEquals("UNSUPPORTED_MEDIA", jsonField(wrongType.body().toString(Charsets.UTF_8), "code"))

            val noName = upload(url, ByteArray(10), fileNameHeader = null)
            assertEquals(400, noName.statusCode())
            assertEquals("INVALID_REQUEST", jsonField(noName.body().toString(Charsets.UTF_8), "code"))

            val badEncoding = upload(url, ByteArray(10), fileNameHeader = "%ZZ%E0%A4%A")
            assertEquals(400, badEncoding.statusCode())
            assertEquals("INVALID_REQUEST", jsonField(badEncoding.body().toString(Charsets.UTF_8), "code"))

            val emptyName = upload(url, ByteArray(10), fileNameHeader = "   ")
            assertEquals(400, emptyName.statusCode())

            // There is no upload size or quota limit: a stream larger than any previous cap is
            // accepted for both declared-length and chunked uploads.
            val bigger = ByteArray(4096) { (it % 97).toByte() }
            val declared = upload(url, bigger, encodeName("big.bin"))
            assertEquals(201, declared.statusCode())
            val declaredId = jsonField(declared.body().toString(Charsets.UTF_8), "fileId")!!
            assertArrayEquals(bigger, store.committedBytes("big.bin"))
            assertTrue(rig.engine.publicUploads.value.any { it.fileId == declaredId })

            val chunked = upload(url, bigger, encodeName("chunked.bin"), chunked = true)
            assertEquals(201, chunked.statusCode())
            assertArrayEquals(bigger, store.committedBytes("chunked.bin"))

            // A storage failure while writing maps to DESTINATION_UNAVAILABLE and aborts the payload.
            store.failAfterBytes = 100
            val failing = upload(url, ByteArray(600), encodeName("fail.bin"))
            assertEquals(507, failing.statusCode())
            assertEquals("DESTINATION_UNAVAILABLE", jsonField(failing.body().toString(Charsets.UTF_8), "code"))
            assertEquals(2, store.committedCount())
            assertEquals(0, store.activeCount())
            assertTrue(rig.engine.publishedFiles.value.isEmpty())
            assertEquals(2, rig.engine.publicUploads.value.size)
        } finally {
            shutdown(rig)
        }
    }

    @Test
    fun uploadPathTraversalNameIsSanitized() = runBlocking {
        val receiveStore = MemoryReceiveStore()
        val store = MemoryReceiveStore()
        val rig = buildEngine("Phone-A", receiveStore, publicUploadStore = store)
        rig.engine.startForeground()
        try {
            val url = "http://127.0.0.1:${rig.engine.status.value.httpPort!!}/api/v1/public/files"
            val response = upload(url, ByteArray(32) { 1 }, encodeName("..\\..\\secret/报告?.txt"))
            assertEquals(201, response.statusCode())
            val name = jsonField(response.body().toString(Charsets.UTF_8), "name")
            assertEquals("报告_.txt", name)
            assertEquals(0, store.activeCount())
            assertArrayEquals(ByteArray(32) { 1 }, store.committedBytes("报告_.txt"))
        } finally {
            shutdown(rig)
        }
    }

    @Test
    fun uploadOutsideAllowedSubnetIsRejectedBeforeCreatingPayload() = runBlocking {
        val store = MemoryReceiveStore()
        val engine = QingzhouEngine(
            localDevice = LocalDevice(UUID.randomUUID().toString(), "Denied", DevicePlatform.ANDROID),
            receiveStore = store,
            networkEnvironment = loopbackEnvironment(),
            config = BackendConfig(),
            discovery = FakeDiscovery(),
            accessPolicyOverride = RemoteAccessPolicy { false }
        )
        engine.startForeground()
        try {
            val port = engine.status.value.httpPort!!
            val response = upload("http://127.0.0.1:$port/api/v1/public/files", ByteArray(32), encodeName("a.txt"))
            assertEquals(403, response.statusCode())
            assertEquals("LAN_ACCESS_DENIED", jsonField(response.body().toString(Charsets.UTF_8), "code"))
            assertEquals(0, store.createdCount)
            assertEquals(0, store.activeCount())
        } finally {
            runCatching { engine.stopToBackground() }
            runCatching { engine.shutdown() }
        }
    }

    @Test
    fun stoppingServiceAbortsActiveBrowserUploadAndRemovesPendingPayload() = runBlocking {
        val receiveStore = MemoryReceiveStore()
        val store = MemoryReceiveStore()
        store.gateWrites = CompletableDeferred()
        val rig = buildEngine("Phone-A", receiveStore, publicUploadStore = store)
        rig.engine.startForeground()
        try {
            val port = rig.engine.status.value.httpPort!!
            val url = "http://127.0.0.1:$port/api/v1/public/files"
            val body = ByteArray(64 * 1024) { 5 }
            val pendingResponse = async(Dispatchers.IO) {
                runCatching { upload(url, body, encodeName("in-flight.bin")) }
            }
            waitUntil(5_000, "upload pending payload created") { store.createdCount == 1 && store.activeCount() == 1 }
            assertTrue(store.created[0].writeCalls >= 1)

            rig.engine.stopToBackground()
            assertTrue(store.activeCount() == 0)
            assertEquals(0, store.committedCount())
            assertTrue(rig.engine.publishedFiles.value.isEmpty())
            assertTrue(rig.engine.publicUploads.value.isEmpty())
            assertEquals(ServiceState.OFFLINE, rig.engine.status.value.state)

            store.gateWrites?.complete(Unit)
            val result = withContext(Dispatchers.IO) { pendingResponse.await() }
            // The HTTP call was torn down with the service; whatever the client observed, nothing
            // was committed and no published entry leaked.
            assertFalse(result.isSuccess && result.getOrNull()?.statusCode() == 201)
            assertEquals(0, store.activeCount())
            assertEquals(0, store.committedCount())
            assertTrue(rig.engine.publishedFiles.value.isEmpty())
            assertTrue(rig.engine.publicUploads.value.isEmpty())
        } finally {
            store.gateWrites?.complete(Unit)
            shutdown(rig)
        }
    }

    @Test
    fun stoppingSharingClearsBrowserUploads() = runBlocking {
        val receiveStore = MemoryReceiveStore()
        val store = MemoryReceiveStore()
        val rig = buildEngine("Phone-A", receiveStore, publicUploadStore = store)
        rig.engine.startForeground()
        try {
            val port = rig.engine.status.value.httpPort!!
            val url = "http://127.0.0.1:$port/api/v1/public/files"
            val uploaded = upload(url, ByteArray(2048) { 9 }, encodeName("web-only.bin"))
            assertEquals(201, uploaded.statusCode())
            assertEquals(1, rig.engine.publicUploads.value.size)
            assertEquals(1, store.committedCount())
            val cleanupCallsAfterStart = store.cleanupCalls
            val receiveCleanupAfterStart = receiveStore.cleanupCalls

            rig.engine.stopToBackground()
            assertTrue(rig.engine.publicUploads.value.isEmpty())
            assertEquals(0, rig.engine.publicChannelFiles().size)
            // The dedicated public-upload store is cleared when sharing stops; the user's receive
            // store is never touched.
            assertEquals(cleanupCallsAfterStart + 1, store.cleanupCalls)
            assertEquals(receiveCleanupAfterStart, receiveStore.cleanupCalls)
        } finally {
            shutdown(rig)
        }
    }
}
