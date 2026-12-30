package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.BackendEvent
import com.fastlan.qingzhou.backend.model.DiscoveredDevice
import com.fastlan.qingzhou.backend.model.OfferSendOutcome
import com.fastlan.qingzhou.backend.model.OutgoingOfferStatus
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.model.TransferPhase
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.protocol.IsoTime
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.protocol.UserMessages
import com.fastlan.qingzhou.backend.transfer.InviteCrypto
import com.fastlan.qingzhou.backend.session.BackendConfig
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class EngineOfferTest {
    private class Pair(
        val a: EngineRig,
        val b: EngineRig,
        val storeA: MemoryReceiveStore,
        val storeB: MemoryReceiveStore
    ) {
        val engineA get() = a.engine
        val engineB get() = b.engine
        val portA get() = engineA.status.value.httpPort!!
        val urlB get() = "http://127.0.0.1:${engineB.status.value.httpPort!!}"

        fun reconnect() {
            connectDevices(a, b)
            connectDevices(b, a)
        }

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
        val pair = Pair(a, b, storeA, storeB)
        pair.reconnect()
        return pair
    }

    private fun responseCode(response: java.net.http.HttpResponse<ByteArray>): String? =
        jsonField(response.body().toString(Charsets.UTF_8), "code")

    private fun responseMessage(response: java.net.http.HttpResponse<ByteArray>): String? =
        jsonField(response.body().toString(Charsets.UTF_8), "message")

    @Test
    fun offerOnlyPromptsUntilAcceptedAndRejectNeverRequestsContent() = runBlocking {
        val pair = startPair()
        try {
            val data = ByteArray(300_000) { ((it * 11) and 0xFF).toByte() }
            val source = BytesSource("photo.jpg", data = data, chunkSize = 70_000)
            val published = pair.engineA.publish(source)
            val targetId = pair.engineB.localDevice.deviceId

            val sent = pair.engineA.sendOffer(targetId, published.fileId)
            assertTrue("unexpected $sent", sent is OfferSendOutcome.Sent)
            sent as OfferSendOutcome.Sent
            assertTrue(sent.expiresAtEpochMillis in (System.currentTimeMillis() + 50_000)..(System.currentTimeMillis() + 61_000))

            waitUntil(description = "offer appears on receiver") { pair.engineB.incomingOffers.value.size == 1 }
            val offer = pair.engineB.incomingOffers.value.single()
            assertEquals(sent.offerId, offer.offerId)
            assertEquals(pair.engineA.localDevice.deviceId, offer.sourceDeviceId)
            assertEquals("PC-A", offer.sourceDeviceName)
            assertEquals(published.fileId, offer.fileId)
            assertEquals("photo.jpg", offer.fileName)
            assertEquals(data.size.toLong(), offer.fileSize)
            assertEquals(pair.portA, offer.sourceHttpPort)
            assertEquals("127.0.0.1", offer.sourceAddress)
            assertEquals(sent.expiresAtEpochMillis, offer.expiresAtEpochMillis)

            val outgoing = pair.engineA.outgoingOffers.value.single()
            assertEquals(sent.offerId, outgoing.offerId)
            assertEquals(OutgoingOfferStatus.WAITING_FOR_RECEIVER, outgoing.status)
            assertNull(outgoing.message)

            // Receiving metadata must not open the source or create a receive payload.
            assertEquals(0, source.openCount.get())
            assertEquals(0, pair.storeB.createdCount)
            assertTrue(pair.engineB.transfers.value.isEmpty())

            // Duplicate submission of the same offerId never creates a second prompt.
            val duplicate = httpPost(
                "${pair.urlB}/api/v1/offers",
                offerJson(
                    offerId = offer.offerId,
                    sourceDeviceId = pair.engineA.localDevice.deviceId,
                    sourceDeviceName = "PC-A",
                    fileId = published.fileId,
                    fileName = published.name,
                    fileSize = published.sizeBytes,
                    expiresAt = IsoTime.format(offer.expiresAtEpochMillis),
                    sourceHttpPort = pair.portA
                )
            )
            assertEquals(409, duplicate.statusCode())
            assertEquals("DUPLICATE_OFFER", responseCode(duplicate))
            assertEquals(1, pair.engineB.incomingOffers.value.size)
            assertEquals(0, source.openCount.get())

            // Accept: only now is the content fetched and saved.
            val accepted = pair.engineB.acceptOffer(offer.offerId)
            assertTrue("unexpected $accepted", accepted is TransferOutcome.Completed)
            accepted as TransferOutcome.Completed
            assertEquals("photo.jpg", accepted.savedFileName)
            assertEquals(data.size.toLong(), accepted.bytes)
            assertArrayEquals(data, pair.storeB.committedBytes("photo.jpg"))
            assertEquals(1, source.openCount.get())
            assertEquals(1, source.closeCount.get())
            assertEquals(1, pair.storeB.createdCount)
            assertEquals(0, pair.storeB.activeCount())
            assertTrue(pair.engineB.incomingOffers.value.isEmpty())

            val receiveSnapshot = pair.engineB.transfers.value.last()
            assertEquals(TransferPhase.COMPLETED, receiveSnapshot.phase)
            assertEquals(offer.offerId, receiveSnapshot.offerId)
            assertEquals("photo.jpg", receiveSnapshot.savedFileName)
            val sendSnapshot = pair.engineA.transfers.value.last()
            assertEquals(TransferPhase.COMPLETED, sendSnapshot.phase)
            assertEquals(data.size.toLong(), sendSnapshot.bytesTransferred)

            // Accepting the same offer twice is rejected and touches no content.
            val twice = pair.engineB.acceptOffer(offer.offerId)
            assertTrue(twice is TransferOutcome.Failed)
            assertEquals(ErrorCode.DUPLICATE_OFFER, (twice as TransferOutcome.Failed).errorCode)
            assertEquals("该接收通知已处理", twice.userMessage)

            // Reject: closes the prompt without any HTTP content request.
            val sent2 = pair.engineA.sendOffer(targetId, published.fileId) as OfferSendOutcome.Sent
            waitUntil(description = "second offer") { pair.engineB.incomingOffers.value.singleOrNull()?.offerId == sent2.offerId }
            val secondOffer = pair.engineB.incomingOffers.value.single()
            assertNotEquals(offer.offerId, secondOffer.offerId)
            assertTrue(pair.engineB.rejectOffer(secondOffer.offerId))
            assertFalse(pair.engineB.rejectOffer(secondOffer.offerId))
            assertTrue(pair.engineB.incomingOffers.value.isEmpty())
            assertEquals(1, source.openCount.get())
            assertEquals(1, pair.storeB.createdCount)

            val afterReject = pair.engineB.acceptOffer(secondOffer.offerId)
            assertTrue(afterReject is TransferOutcome.Failed)
            assertEquals(ErrorCode.INVALID_REQUEST, (afterReject as TransferOutcome.Failed).errorCode)
            assertEquals("该接收通知已拒绝", afterReject.userMessage)
            assertEquals(1, source.openCount.get())

            val unknown = pair.engineB.acceptOffer("never-seen-offer")
            assertTrue(unknown is TransferOutcome.Failed)
            assertEquals(ErrorCode.INVALID_REQUEST, (unknown as TransferOutcome.Failed).errorCode)
            assertEquals("邀请已失效", unknown.userMessage)
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun offerEndpointValidatesEveryFieldAndProtectsAgainstFloods() = runBlocking {
        val pair = startPair()
        try {
            val source = BytesSource("photo.jpg", data = ByteArray(1024) { 1 })
            val published = pair.engineA.publish(source)
            val aId = pair.engineA.localDevice.deviceId
            val port = pair.portA
            val url = "${pair.urlB}/api/v1/offers"

            fun valid(
                offerId: String = UUID.randomUUID().toString(),
                sourceDeviceId: String = aId,
                sourceHttpPort: Int? = port,
                expiresAt: String = IsoTime.format(System.currentTimeMillis() + 60_000),
                extra: String = ""
            ) = offerJson(
                offerId = offerId,
                sourceDeviceId = sourceDeviceId,
                sourceDeviceName = "PC-A",
                fileId = published.fileId,
                fileName = "photo.jpg",
                fileSize = 1024L,
                expiresAt = expiresAt,
                sourceHttpPort = sourceHttpPort,
                extra = extra
            )

            // Valid Windows-like offer with an explicit offset timestamp and protocolVersion field.
            val offsetExpiry = OffsetDateTime.now().plusSeconds(45).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            val firstId = UUID.randomUUID().toString()
            val ok = httpPost(url, valid(offerId = firstId, expiresAt = offsetExpiry, extra = ",\"protocolVersion\":1"))
            assertEquals(200, ok.statusCode())
            assertTrue(ok.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))
            assertEquals(firstId, jsonField(ok.body().toString(Charsets.UTF_8), "offerId"))
            assertEquals("accepted", jsonField(ok.body().toString(Charsets.UTF_8), "status"))
            assertEquals(1, pair.engineB.incomingOffers.value.size)
            assertEquals(offsetExpiry.let(IsoTime::parseToMillis), pair.engineB.incomingOffers.value.single().expiresAtEpochMillis)

            // Duplicate offerId.
            val dup = httpPost(url, valid(offerId = firstId))
            assertEquals(409, dup.statusCode())
            assertEquals("DUPLICATE_OFFER", responseCode(dup))
            assertTrue(dup.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))

            suspend fun expectError(body: String, expectedStatus: Int, expectedCode: String, contentType: String = "application/json; charset=utf-8", label: String) {
                val before = pair.engineB.incomingOffers.value.size
                val resp = httpPost(url, body, contentType)
                assertEquals("[$label] body=${resp.body().toString(Charsets.UTF_8)}", expectedStatus, resp.statusCode())
                assertEquals("[$label]", expectedCode, responseCode(resp))
                val text = resp.body().toString(Charsets.UTF_8)
                assertFalse("[$label] must not leak stack traces: $text", text.contains("Exception") || text.contains("at com."))
                assertNotNull("[$label] message", responseMessage(resp))
                if (expectedCode != "DUPLICATE_OFFER") {
                    assertEquals("[$label] must not create a prompt", before, pair.engineB.incomingOffers.value.size)
                }
            }

            val template = valid()
            expectError(template, 415, "UNSUPPORTED_MEDIA", contentType = "text/plain", label = "wrong content type")
            expectError(template, 415, "UNSUPPORTED_MEDIA", contentType = "application/xml", label = "xml content type")
            expectError("{", 400, "INVALID_REQUEST", label = "malformed json")
            expectError("[]", 400, "INVALID_REQUEST", label = "json array")
            expectError(template.replace(Regex(",\"fileName\":\"[^\"]*\""), ""), 400, "INVALID_REQUEST", label = "missing fileName")
            expectError(template.replace(Regex(",\"inviteToken\":\"[^\"]*\""), ""), 400, "INVALID_REQUEST", label = "missing inviteToken")
            expectError(template.replace(Regex("\"inviteToken\":\"[^\"]*\""), "\"inviteToken\":\"short\""), 400, "INVALID_REQUEST", label = "malformed inviteToken")
            expectError(template.replace(Regex("\"offerId\":\"[^\"]*\","), ""), 400, "INVALID_REQUEST", label = "missing offerId")
            expectError(template.replace(Regex("\"sourceHttpPort\":\\d+"), "\"sourceHttpPort\":null"), 400, "INVALID_REQUEST", label = "null port")
            expectError(template.replace(Regex(",\"sourceHttpPort\":\\d+"), ""), 400, "INVALID_REQUEST", label = "missing port")
            expectError(template.replace(Regex("\"expiresAt\":\"[^\"]*\""), "\"expiresAt\":\"not-a-date\""), 400, "INVALID_REQUEST", label = "bad expiry")
            expectError(template.replace(Regex("\"expiresAt\":\"[^\"]*\""), "\"expiresAt\":12345"), 400, "INVALID_REQUEST", label = "numeric expiry")
            expectError(template.replace("\"fileSize\":1024", "\"fileSize\":-1"), 400, "INVALID_REQUEST", label = "negative size")
            expectError(template.replace("\"fileSize\":1024", "\"fileSize\":\"1024\""), 400, "INVALID_REQUEST", label = "string size")
            expectError(valid(sourceHttpPort = 0), 400, "INVALID_REQUEST", label = "port zero")
            expectError(valid(sourceHttpPort = if (port == 65535) 65534 else port + 1), 400, "INVALID_REQUEST", label = "port mismatch")
            expectError(valid(sourceDeviceId = UUID.randomUUID().toString()), 409, "DEVICE_OFFLINE", label = "unknown sender")
            expectError(valid(expiresAt = IsoTime.format(System.currentTimeMillis() - 1_000)), 409, "OFFER_EXPIRED", label = "already expired")
            expectError(valid(expiresAt = IsoTime.format(System.currentTimeMillis() + 10 * 60_000)), 400, "INVALID_REQUEST", label = "expiry too far")
            expectError(
                template.replace("\"fileName\":\"photo.jpg\"", "\"fileName\":\"" + "a".repeat(600) + "\""),
                400, "INVALID_REQUEST", label = "fileName too long"
            )
            expectError(
                template.replace("\"fileName\":\"photo.jpg\"", "\"fileName\":\"   \""),
                400, "INVALID_REQUEST", label = "blank fileName"
            )
            expectError(valid(extra = ",\"protocolVersion\":2"), 400, "UNSUPPORTED_PROTOCOL", label = "unsupported protocol")
            expectError(template.dropLast(1) + ",\"padding\":\"" + "x".repeat(20_000) + "\"}", 400, "INVALID_REQUEST", label = "oversized body")

            // Pending offers are capped; rejecting one makes room again.
            while (pair.engineB.incomingOffers.value.size < 16) {
                val resp = httpPost(url, valid())
                assertEquals(200, resp.statusCode())
            }
            assertEquals(16, pair.engineB.incomingOffers.value.size)
            val flooded = httpPost(url, valid())
            assertEquals(503, flooded.statusCode())
            assertEquals("SERVICE_UNAVAILABLE", responseCode(flooded))
            assertEquals("待处理邀请过多，请稍后重试", responseMessage(flooded))
            assertEquals(16, pair.engineB.incomingOffers.value.size)

            val toReject = pair.engineB.incomingOffers.value.first().offerId
            assertTrue(pair.engineB.rejectOffer(toReject))
            val afterReject = httpPost(url, valid())
            assertEquals(200, afterReject.statusCode())
            assertEquals(16, pair.engineB.incomingOffers.value.size)

            // Nothing in the offer path ever opened the source file.
            assertEquals(0, source.openCount.get())
            assertEquals(0, pair.storeB.createdCount)
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun pendingOffersExpireOrResolveWhenSenderGoesOffline() = runBlocking {
        val pair = startPair(configB = BackendConfig(offerSweepIntervalMillis = 40L))
        try {
            val events = CopyOnWriteArrayList<BackendEvent>()
            val collector = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                pair.engineB.events.collect { events += it }
            }
            val aId = pair.engineA.localDevice.deviceId

            // 1. Offer that expires while pending.
            val shortLived = UUID.randomUUID().toString()
            val body = offerJson(
                offerId = shortLived,
                sourceDeviceId = aId,
                fileId = UUID.randomUUID().toString(),
                fileName = "short.txt",
                fileSize = null,
                expiresAt = IsoTime.format(System.currentTimeMillis() + 350),
                sourceHttpPort = pair.portA
            )
            val accepted = httpPost("${pair.urlB}/api/v1/offers", body)
            assertEquals(200, accepted.statusCode())
            assertTrue(pair.engineB.incomingOffers.value.any { it.offerId == shortLived })
            waitUntil(3_000, "offer expires") {
                pair.engineB.incomingOffers.value.none { it.offerId == shortLived } &&
                    events.any { it is BackendEvent.IncomingOfferExpired && it.offerId == shortLived }
            }
            val expiredEvent = events.filterIsInstance<BackendEvent.IncomingOfferExpired>().first { it.offerId == shortLived }
            assertEquals("short.txt", expiredEvent.fileName)
            val acceptExpired = pair.engineB.acceptOffer(shortLived)
            assertTrue(acceptExpired is TransferOutcome.Failed)
            assertEquals(ErrorCode.OFFER_EXPIRED, (acceptExpired as TransferOutcome.Failed).errorCode)
            assertEquals("邀请已过期", acceptExpired.userMessage)

            // 2. Pending offer disappears when its sender is no longer discovered.
            val secondId = UUID.randomUUID().toString()
            val second = httpPost(
                "${pair.urlB}/api/v1/offers",
                offerJson(offerId = secondId, sourceDeviceId = aId, fileId = UUID.randomUUID().toString(), fileName = "second.txt", sourceHttpPort = pair.portA)
            )
            assertEquals(200, second.statusCode())
            assertEquals(1, pair.engineB.incomingOffers.value.size)
            // The sender disappears from discovery and the user taps "接收" before the next sweep.
            pair.b.discovery.remove(aId)
            val acceptOffline = pair.engineB.acceptOffer(secondId)
            assertTrue(acceptOffline is TransferOutcome.Failed)
            assertEquals(ErrorCode.OFFER_EXPIRED, (acceptOffline as TransferOutcome.Failed).errorCode)
            assertEquals("对方已离线，邀请已失效", acceptOffline.userMessage)
            assertTrue(pair.engineB.incomingOffers.value.isEmpty())
            waitUntil(description = "expiry event emitted for offline sender") {
                events.any { it is BackendEvent.IncomingOfferExpired && it.offerId == secondId }
            }
            collector.cancel()
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun outgoingOffersTrackWaitingExpiryOfflineAndSendFailures() = runBlocking {
        val pair = startPair(configA = BackendConfig(offerTtlMillis = 400L, offerSweepIntervalMillis = 40L))
        try {
            val events = CopyOnWriteArrayList<BackendEvent>()
            val collector = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                pair.engineA.events.collect { events += it }
            }
            val source = BytesSource("doc.pdf", data = ByteArray(2048) { 7 })
            val published = pair.engineA.publish(source)
            val targetId = pair.engineB.localDevice.deviceId

            // 1. Normal send -> waiting -> sender-side expiry.
            val sent = pair.engineA.sendOffer(targetId, published.fileId)
            assertTrue(sent is OfferSendOutcome.Sent)
            sent as OfferSendOutcome.Sent
            assertEquals(OutgoingOfferStatus.WAITING_FOR_RECEIVER, pair.engineA.outgoingOffers.value.single().status)
            waitUntil(3_000, "outgoing offer expires") {
                val offer = pair.engineA.outgoingOffers.value.firstOrNull { it.offerId == sent.offerId }
                offer?.status == OutgoingOfferStatus.EXPIRED && events.any { it is BackendEvent.OutgoingOfferExpired && it.offerId == sent.offerId }
            }
            val expired = pair.engineA.outgoingOffers.value.first { it.offerId == sent.offerId }
            assertEquals("邀请已过期", expired.message)

            // 2. Target disappears from discovery while waiting.
            val sent2 = pair.engineA.sendOffer(targetId, published.fileId) as OfferSendOutcome.Sent
            waitUntil(description = "second waiting") {
                pair.engineA.outgoingOffers.value.any { it.offerId == sent2.offerId && it.status == OutgoingOfferStatus.WAITING_FOR_RECEIVER }
            }
            pair.a.discovery.remove(targetId)
            waitUntil(3_000, "outgoing offer expires when target offline") {
                pair.engineA.outgoingOffers.value.first { it.offerId == sent2.offerId }.status == OutgoingOfferStatus.EXPIRED
            }
            val offlineExpired = pair.engineA.outgoingOffers.value.first { it.offerId == sent2.offerId }
            assertEquals("对方已离线，邀请已失效", offlineExpired.message)
            pair.reconnect()

            // 3. Validation failures do not create outgoing records.
            val before = pair.engineA.outgoingOffers.value.size
            val missingFile = pair.engineA.sendOffer(targetId, UUID.randomUUID().toString())
            assertTrue(missingFile is OfferSendOutcome.Failed)
            assertEquals(ErrorCode.FILE_NOT_FOUND, (missingFile as OfferSendOutcome.Failed).errorCode)
            assertEquals("请先选择要发送的文件", missingFile.userMessage)
            val missingDevice = pair.engineA.sendOffer(UUID.randomUUID().toString(), published.fileId)
            assertTrue(missingDevice is OfferSendOutcome.Failed)
            assertEquals(ErrorCode.DEVICE_OFFLINE, (missingDevice as OfferSendOutcome.Failed).errorCode)
            assertEquals(UserMessages.PEER_OFFLINE, missingDevice.userMessage)
            assertEquals(before, pair.engineA.outgoingOffers.value.size)

            // 4. Target's HTTP server is gone -> send failure, no endless waiting.
            val third = pair.engineA.sendOffer(targetId, published.fileId) as OfferSendOutcome.Sent
            pair.engineB.stopToBackground()
            val failedSend = pair.engineA.sendOffer(targetId, published.fileId)
            assertTrue(failedSend is OfferSendOutcome.Failed)
            failedSend as OfferSendOutcome.Failed
            assertEquals(ErrorCode.INTERNAL_ERROR, failedSend.errorCode)
            assertEquals(UserMessages.OFFER_SEND_FAILED, failedSend.userMessage)
            val failedRecord = pair.engineA.outgoingOffers.value.last()
            assertEquals(OutgoingOfferStatus.FAILED, failedRecord.status)
            assertEquals(UserMessages.OFFER_SEND_FAILED, failedRecord.message)
            assertNotNull(third)

            pair.engineB.startForeground()
            pair.reconnect()

            // 5. Going offline expires offers that were still waiting.
            val waiting = pair.engineA.sendOffer(targetId, published.fileId) as OfferSendOutcome.Sent
            assertTrue(pair.engineA.outgoingOffers.value.any { it.offerId == waiting.offerId && it.status == OutgoingOfferStatus.WAITING_FOR_RECEIVER })
            pair.engineA.stopToBackground()
            val stopped = pair.engineA.outgoingOffers.value.first { it.offerId == waiting.offerId }
            assertEquals(OutgoingOfferStatus.EXPIRED, stopped.status)
            assertTrue(
                stopped.message == "当前已离线，邀请已失效" ||
                    stopped.message == "对方已离线，邀请已失效"
            )

            val offlineSend = pair.engineA.sendOffer(targetId, published.fileId)
            assertTrue(offlineSend is OfferSendOutcome.Failed)
            assertEquals(ErrorCode.DEVICE_OFFLINE, (offlineSend as OfferSendOutcome.Failed).errorCode)
            assertEquals(UserMessages.SELF_OFFLINE, offlineSend.userMessage)

            // 6. Offer metadata never opens the published source.
            assertEquals(0, source.openCount.get())
            assertTrue(pair.engineA.status.value.state == ServiceState.OFFLINE)
            collector.cancel()
        } finally {
            pair.shutdown()
        }
    }

    @Test
    fun privateFilesRequireInvitationAndInvitationDownloadsAreEncrypted() = runBlocking {
        val pair = startPair()
        try {
            val urlA = "http://127.0.0.1:${pair.portA}"
            val data = ByteArray(300_000) { ((it * 17 + 5) and 0xFF).toByte() }
            val source = BytesSource("secret.bin", data = data, chunkSize = 70_000)
            val published = pair.engineA.publish(source) // private by default
            val listing = httpGet("$urlA/api/v1/files").body().toString(Charsets.UTF_8)
            assertTrue(listing, listing.contains("\"fileId\":\"${published.fileId}\""))
            assertTrue(listing, listing.contains("\"visibility\":\"private\""))

            // The file is visible on the device detail list, but without approval/invitation its content is refused.
            val noInvite = httpGet("$urlA/api/v1/files/${published.fileId}/content")
            assertEquals(403, noInvite.statusCode())
            assertEquals("INVITE_INVALID", responseCode(noInvite))
            val bogus = rawHttp.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create("$urlA/api/v1/files/${published.fileId}/content"))
                    .header(Protocol.HEADER_INVITE, "b".repeat(64))
                    .GET().timeout(java.time.Duration.ofSeconds(10)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofByteArray()
            )
            assertEquals(403, bogus.statusCode())
            assertEquals(0, source.openCount.get())

            // The invited device receives the metadata + token in the offer.
            val sent = pair.engineA.sendOffer(pair.engineB.localDevice.deviceId, published.fileId)
            assertTrue("unexpected $sent", sent is OfferSendOutcome.Sent)
            waitUntil(description = "offer arrives") { pair.engineB.incomingOffers.value.size == 1 }
            val offer = pair.engineB.incomingOffers.value.single()
            assertTrue(InviteCrypto.isValidToken(offer.inviteToken))

            // The invited device can fetch the raw payload, but it is AES-CTR ciphertext of the
            // same length; the token-derived key decrypts it back to the original bytes.
            val rawResponse = rawHttp.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create("$urlA/api/v1/files/${published.fileId}/content"))
                    .header(Protocol.HEADER_INVITE, offer.inviteToken)
                    .GET().timeout(java.time.Duration.ofSeconds(10)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofByteArray()
            )
            assertEquals(200, rawResponse.statusCode())
            val ciphertext = rawResponse.body()
            assertEquals(data.size, ciphertext.size)
            assertFalse(ciphertext.contentEquals(data))
            val decipher = InviteCrypto.cipherFor(offer.inviteToken, published.fileId, javax.crypto.Cipher.DECRYPT_MODE)
            val plain = decipher.doFinal(ciphertext)
            assertArrayEquals(data, plain)

            // Accepting the offer decrypts transparently and saves the original bytes.
            val accepted = pair.engineB.acceptOffer(offer.offerId)
            assertTrue("unexpected $accepted", accepted is TransferOutcome.Completed)
            assertArrayEquals(data, pair.storeB.committedBytes("secret.bin"))
        } finally {
            pair.shutdown()
        }
    }
}
