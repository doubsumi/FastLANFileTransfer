package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.DevicePlatform
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.net.RemoteAccessPolicy
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.protocol.UserMessages
import com.fastlan.qingzhou.backend.session.BackendConfig
import com.fastlan.qingzhou.backend.session.QingzhouEngine
import com.fastlan.qingzhou.backend.session.RemoteFilesOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class PublicChannelTest {
    private suspend fun startPair(): Triple<EngineRig, EngineRig, Pair<Int, Int>> {
        val storeA = MemoryReceiveStore()
        val storeB = MemoryReceiveStore()
        val a = buildEngine("PC-A", storeA)
        val b = buildEngine("Phone-B", storeB)
        a.engine.startForeground()
        b.engine.startForeground()
        connectDevices(a, b)
        connectDevices(b, a)
        return Triple(a, b, a.engine.status.value.httpPort!! to b.engine.status.value.httpPort!!)
    }

    private suspend fun shutdown(a: EngineRig, b: EngineRig) {
        runCatching { b.engine.stopToBackground() }
        runCatching { a.engine.stopToBackground() }
        runCatching { b.engine.shutdown() }
        runCatching { a.engine.shutdown() }
    }

    @Test
    fun visibilityControlsPublicListingAndContentEndpoint() = runBlocking {
        val (a, b, ports) = startPair()
        val portA = ports.first
        val urlA = "http://127.0.0.1:$portA"
        try {
            val data = ByteArray(400_000) { ((it * 5) and 0xFF).toByte() }
            val source = BytesSource("公共 报告.pdf", data = data, chunkSize = 64 * 1024)
            val published = a.engine.publish(source)
            assertEquals(FileVisibility.PRIVATE, published.visibility)
            assertEquals(FileVisibility.PRIVATE, a.engine.publishedFiles.value.single().visibility)
            assertEquals(0, source.openCount.get())

            // New files are private: absent from the public channel, still reachable for device detail.
            assertEquals("{\"files\":[]}", httpGet("$urlA/api/v1/public/files").body().toString(Charsets.UTF_8))
            val privatePublic = httpGet("$urlA/api/v1/public/files/${published.fileId}/content")
            assertEquals(404, privatePublic.statusCode())
            assertEquals("FILE_NOT_FOUND", jsonField(privatePublic.body().toString(Charsets.UTF_8), "code"))
            assertEquals(0, source.openCount.get())
            // Private files are visible on the device detail listing (marked private), but cannot
            // be downloaded without the source device's approval / an invitation token.
            val privateListing = httpGet("$urlA/api/v1/files").body().toString(Charsets.UTF_8)
            assertTrue(privateListing, privateListing.contains("\"fileId\":\"${published.fileId}\""))
            assertTrue(privateListing, privateListing.contains("\"visibility\":\"private\""))
            assertTrue(privateListing, privateListing.contains("\"name\":\"公共 报告.pdf\""))
            val privateDetail = httpGet("$urlA/api/v1/files/${published.fileId}/content")
            assertEquals(403, privateDetail.statusCode())
            assertEquals("INVITE_INVALID", jsonField(privateDetail.body().toString(Charsets.UTF_8), "code"))
            assertEquals(0, source.openCount.get())

            // Toggle public: memory-only, visible on the public channel, browser friendly download headers.
            assertTrue(a.engine.setVisibility(published.fileId, FileVisibility.PUBLIC))
            assertFalse(a.engine.setVisibility(published.fileId, FileVisibility.PUBLIC)) // already public
            assertEquals(FileVisibility.PUBLIC, a.engine.publishedFiles.value.single().visibility)

            val publicList = httpGet("$urlA/api/v1/public/files")
            assertEquals(200, publicList.statusCode())
            val publicText = publicList.body().toString(Charsets.UTF_8)
            assertTrue(publicText, publicText.contains("\"fileId\":\"${published.fileId}\""))
            assertTrue(publicText, publicText.contains("\"name\":\"公共 报告.pdf\""))
            assertTrue(publicText, publicText.contains("\"size\":400000"))

            val publicContent = httpGet("$urlA/api/v1/public/files/${published.fileId}/content")
            assertEquals(200, publicContent.statusCode())
            assertArrayEquals(data, publicContent.body())
            assertEquals("application/octet-stream", publicContent.headers().firstValue("Content-Type").orElse(""))
            assertEquals("identity", publicContent.headers().firstValue("Content-Encoding").orElse(""))
            assertEquals(data.size.toString(), publicContent.headers().firstValue("Content-Length").orElse(""))
            assertEquals("no-store", publicContent.headers().firstValue("Cache-Control").orElse(""))
            val disposition = publicContent.headers().firstValue("Content-Disposition").orElse("")
            assertTrue(disposition, disposition.startsWith("attachment; filename=\""))
            assertTrue(disposition, disposition.contains("filename*=UTF-8''"))
            assertTrue(disposition, disposition.contains("%E5%85%AC%E5%85%B1%20%E6%8A%A5%E5%91%8A.pdf"))
            // One open so far: this public-endpoint request.
            assertEquals(1, source.openCount.get())

            // Non-public listing still shows the file, now marked public; public device-detail download works.
            val all = httpGet("$urlA/api/v1/files").body().toString(Charsets.UTF_8)
            assertTrue(all, all.contains(published.fileId))
            assertTrue(all, all.contains("\"visibility\":\"public\""))
            assertEquals(200, httpGet("$urlA/api/v1/files/${published.fileId}/content").statusCode())
            assertEquals(2, source.openCount.get())

            // Back to private: disappears from the public channel, remains on device details, public content 404.
            assertTrue(a.engine.setVisibility(published.fileId, FileVisibility.PRIVATE))
            assertEquals("{\"files\":[]}", httpGet("$urlA/api/v1/public/files").body().toString(Charsets.UTF_8))
            val afterPrivateList = httpGet("$urlA/api/v1/files").body().toString(Charsets.UTF_8)
            assertTrue(afterPrivateList, afterPrivateList.contains(published.fileId))
            assertTrue(afterPrivateList, afterPrivateList.contains("\"visibility\":\"private\""))
            val afterPrivate = httpGet("$urlA/api/v1/public/files/${published.fileId}/content")
            assertEquals(404, afterPrivate.statusCode())
            assertEquals("FILE_NOT_FOUND", jsonField(afterPrivate.body().toString(Charsets.UTF_8), "code"))
            assertFalse(a.engine.setVisibility("missing-file", FileVisibility.PUBLIC))
        } finally {
            shutdown(a, b)
        }
    }

    @Test
    fun remotePublicListingAndPublicDownloadUsePublicEndpoint() = runBlocking {
        val (a, b, _) = startPair()
        try {
            val publicData = ByteArray(150_000) { (it % 199).toByte() }
            val privateSource = BytesSource("私有.txt", data = ByteArray(10) { 1 })
            val publicSource = BytesSource("公开资料.zip", data = publicData, chunkSize = 40_000)
            val private = a.engine.publish(privateSource)
            val pub = a.engine.publish(publicSource, FileVisibility.PUBLIC)
            assertEquals(FileVisibility.PRIVATE, private.visibility)

            val listed = b.engine.listRemotePublicFiles(a.engine.localDevice.deviceId)
            assertTrue(listed is RemoteFilesOutcome.Success)
            val files = (listed as RemoteFilesOutcome.Success).files
            assertEquals(1, files.size)
            assertEquals(pub.fileId, files.single().fileId)
            assertEquals("公开资料.zip", files.single().name)
            assertEquals(publicData.size.toLong(), files.single().sizeBytes)

            // Public content download succeeds and lands through the single pending receive path.
            val downloaded = b.engine.downloadRemoteFile(
                a.engine.localDevice.deviceId,
                files.single().fileId,
                files.single().name,
                files.single().sizeBytes,
                publicContent = true
            )
            assertTrue("unexpected $downloaded", downloaded is TransferOutcome.Completed)
            assertArrayEquals(publicData, (b.store as MemoryReceiveStore).committedBytes("公开资料.zip"))

            // Device-detail listing exposes both files, with visibility so the UI knows a private
            // file needs a download application before its content can be fetched.
            val detail = b.engine.listRemoteFiles(a.engine.localDevice.deviceId)
            val detailFiles = (detail as RemoteFilesOutcome.Success).files
            assertEquals(2, detailFiles.size)
            assertEquals(FileVisibility.PRIVATE, detailFiles.first { it.fileId == private.fileId }.visibility)
            assertEquals(FileVisibility.PUBLIC, detailFiles.first { it.fileId == pub.fileId }.visibility)

            // If the sender hides the file, a public-endpoint request returns 404 before creating a payload.
            a.engine.setVisibility(pub.fileId, FileVisibility.PRIVATE)
            val createdBefore = (b.store as MemoryReceiveStore).createdCount
            val denied = b.engine.downloadRemoteFile(
                a.engine.localDevice.deviceId,
                pub.fileId,
                pub.name,
                pub.sizeBytes,
                publicContent = true
            )
            assertTrue(denied is TransferOutcome.Failed)
            assertEquals(ErrorCode.FILE_NOT_FOUND, (denied as TransferOutcome.Failed).errorCode)
            assertEquals(UserMessages.SOURCE_UNAVAILABLE, denied.userMessage)
            assertEquals(createdBefore, (b.store as MemoryReceiveStore).createdCount)

            // Missing device / offline engine outcomes are reported without touching files.
            val offline = b.engine.listRemotePublicFiles("missing-device")
            assertTrue(offline is RemoteFilesOutcome.Failed)
            assertEquals(UserMessages.PEER_OFFLINE, (offline as RemoteFilesOutcome.Failed).userMessage)
            a.engine.stopToBackground()
            assertNull(a.engine.browserUrl())
            assertTrue(b.engine.listRemotePublicFiles(a.engine.localDevice.deviceId) is RemoteFilesOutcome.Failed)
        } finally {
            shutdown(a, b)
        }
    }

    @Test
    fun sharedWebPageAssetsAreServedFromClasspath() = runBlocking {
        val (a, b, ports) = startPair()
        val portA = ports.first
        val urlA = "http://127.0.0.1:$portA"
        try {
            assertEquals("http://127.0.0.1:$portA/web/", a.engine.browserUrl())

            val index = httpGet("$urlA/web/")
            assertEquals(200, index.statusCode())
            assertTrue(index.headers().firstValue("Content-Type").orElse("").startsWith("text/html"))
            val html = index.body().toString(Charsets.UTF_8)
            assertTrue(html, html.contains("轻舟"))
            assertTrue(html, html.contains("公共频道"))
            assertTrue(html, html.contains("assets/app.css"))
            assertTrue(html, html.contains("assets/app.js"))

            val noSlash = httpGet("$urlA/web")
            assertEquals(200, noSlash.statusCode())
            assertTrue(noSlash.body().toString(Charsets.UTF_8).contains("轻舟"))

            val css = httpGet("$urlA/web/assets/app.css")
            assertEquals(200, css.statusCode())
            assertTrue(css.headers().firstValue("Content-Type").orElse("").startsWith("text/css"))
            assertTrue(css.body().toString(Charsets.UTF_8).contains("#fff1f5"))

            val js = httpGet("$urlA/web/assets/app.js")
            assertEquals(200, js.statusCode())
            assertTrue(js.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"))
            val script = js.body().toString(Charsets.UTF_8)
            assertTrue(script.contains("/api/v1/public/files"))
            assertTrue(script.contains("fileId"))

            val svg = httpGet("$urlA/web/assets/logo.svg")
            assertEquals(200, svg.statusCode())
            assertEquals("image/svg+xml", svg.headers().firstValue("Content-Type").orElse(""))
            assertTrue(svg.body().toString(Charsets.UTF_8).contains("轻舟"))

            val icon = httpGet("$urlA/web/assets/apple-touch-icon.png")
            assertEquals(200, icon.statusCode())
            assertEquals("image/png", icon.headers().firstValue("Content-Type").orElse(""))
            assertTrue(icon.body().size > 500)
            assertEquals("nosniff", icon.headers().firstValue("X-Content-Type-Options").orElse(""))
            assertEquals("no-store", icon.headers().firstValue("Cache-Control").orElse(""))

            assertEquals(404, httpGet("$urlA/web/does-not-exist.html").statusCode())
            assertEquals(404, httpGet("$urlA/web/%2e%2e/secret.txt").statusCode())
            assertEquals(404, httpGet("$urlA/web/assets/").statusCode())

            // Unsupported methods still receive the JSON error envelope.
            val postWeb = httpPost("$urlA/web/", "{}")
            assertEquals(404, postWeb.statusCode())
        } finally {
            shutdown(a, b)
        }
    }

    @Test
    fun webAndPublicEndpointsRejectSourcesOutsideAllowedSubnets() = runBlocking {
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
            assertEquals(ServiceState.ONLINE, engine.status.value.state)
            val source = BytesSource("file.txt", data = ByteArray(100) { 1 })
            val published = engine.publish(source, FileVisibility.PUBLIC)
            val port = engine.status.value.httpPort!!
            val web = httpGet("http://127.0.0.1:$port/web/")
            assertEquals(403, web.statusCode())
            assertTrue(web.body().toString(Charsets.UTF_8).contains("仅允许同一局域网设备访问"))
            val asset = httpGet("http://127.0.0.1:$port/web/assets/app.css")
            assertEquals(403, asset.statusCode())
            val list = httpGet("http://127.0.0.1:$port/api/v1/public/files")
            assertEquals(403, list.statusCode())
            assertEquals("LAN_ACCESS_DENIED", jsonField(list.body().toString(Charsets.UTF_8), "code"))
            val content = httpGet("http://127.0.0.1:$port/api/v1/public/files/${published.fileId}/content")
            assertEquals(403, content.statusCode())
            assertEquals(0, source.openCount.get())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun foregroundRestartReusesHttpPortSoBrowserLinksStayValid() = runBlocking {
        val rig = buildEngine("Phone-A", MemoryReceiveStore())
        rig.engine.startForeground()
        try {
            val firstPort = rig.engine.status.value.httpPort!!
            assertEquals("http://127.0.0.1:$firstPort/web/", rig.engine.browserUrl())
            rig.engine.stopToBackground()
            assertNull(rig.engine.browserUrl())
            assertEquals(ServiceState.OFFLINE, rig.engine.status.value.state)
            rig.engine.startForeground()
            val secondPort = rig.engine.status.value.httpPort!!
            assertEquals(firstPort, secondPort)
            assertEquals("http://127.0.0.1:$secondPort/web/", rig.engine.browserUrl())

            // A file published after returning to foreground is visible at the previously copied link.
            val source = BytesSource("shared.txt", data = ByteArray(16) { 7 })
            val info = rig.engine.publish(source, FileVisibility.PUBLIC)
            val listing = httpGet("http://127.0.0.1:$firstPort/api/v1/public/files").body().toString(Charsets.UTF_8)
            assertTrue(listing, listing.contains("\"fileId\":\"${info.fileId}\""))
        } finally {
            runCatching { rig.engine.stopToBackground() }
            runCatching { rig.engine.shutdown() }
        }
    }

    @Test
    fun webChannelAggregatesLocalAndNearbyPublicFilesForBrowser() = runBlocking {
        val (a, b, ports) = startPair()
        val portA = ports.first
        val portB = ports.second
        val urlA = "http://127.0.0.1:$portA"
        val urlB = "http://127.0.0.1:$portB"
        try {
            val localPublic = a.engine.publish(BytesSource("A公开.txt", data = ByteArray(32) { 1 }), FileVisibility.PUBLIC)
            a.engine.publish(BytesSource("A私有.txt", data = ByteArray(16) { 2 }), FileVisibility.PRIVATE)
            b.engine.publish(BytesSource("手机 上传.pdf", data = ByteArray(64) { 3 }), FileVisibility.PUBLIC)

            // Browser on B's host sees B's own public file plus A's public file with an absolute
            // download URL that points at the device owning the file.
            val webB = httpGet("$urlB/api/v1/web/files")
            assertEquals(200, webB.statusCode())
            val textB = webB.body().toString(Charsets.UTF_8)
            assertTrue(textB, textB.contains("\"name\":\"手机 上传.pdf\""))
            assertTrue(textB, textB.contains("\"name\":\"A公开.txt\""))
            assertFalse(textB, textB.contains("A私有.txt"))
            assertTrue(textB, textB.contains("\"local\":true"))
            assertTrue(textB, textB.contains("\"local\":false"))
            assertTrue(
                textB,
                textB.contains("\"downloadUrl\":\"http://127.0.0.1:$portA/api/v1/public/files/${localPublic.fileId}/content\"")
            )

            // Remote content is downloadable straight from the browser; public GET endpoints are CORS-readable.
            val remoteContent = httpGet("$urlA/api/v1/public/files/${localPublic.fileId}/content")
            assertEquals(200, remoteContent.statusCode())
            assertEquals("*", remoteContent.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
            assertEquals("*", httpGet("$urlA/api/v1/public/files").headers().firstValue("Access-Control-Allow-Origin").orElse(""))
        } finally {
            shutdown(a, b)
        }
    }
}
