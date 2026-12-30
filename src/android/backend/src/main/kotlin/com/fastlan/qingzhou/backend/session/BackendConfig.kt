package com.fastlan.qingzhou.backend.session

import com.fastlan.qingzhou.backend.model.RemoteFileInfo
import com.fastlan.qingzhou.backend.net.DiscoveryConfig
import com.fastlan.qingzhou.backend.protocol.Protocol

data class BackendConfig(
    /** Application-level copy buffer, allocated once per active transfer and reused. */
    val transferBufferBytes: Int = Protocol.RECOMMENDED_TRANSFER_BUFFER_BYTES,
    /** Validity of outgoing invitations and upper bound accepted for incoming ones. */
    val offerTtlMillis: Long = Protocol.OFFER_TTL_MILLIS,
    val maxOfferLifetimeMillis: Long = 5 * 60_000L,
    val offerSweepIntervalMillis: Long = 250L,
    val maxPendingOffers: Int = Protocol.MAX_PENDING_OFFERS,
    val maxPendingDownloadRequests: Int = Protocol.MAX_PENDING_DOWNLOAD_REQUESTS,
    val downloadRequestPollMillis: Long = 400L,
    /** Shared progress snapshot period; 250 ms caps UI progress updates at 4 per second. */
    val progressIntervalMillis: Long = 250L,
    val maxFinishedTransferEntries: Int = 8,
    val maxOutgoingOffers: Int = 8,
    val httpConnectTimeoutMillis: Long = 5_000L,
    val httpSocketTimeoutMillis: Long = 60_000L,
    val httpJsonTimeoutMillis: Long = 10_000L,
    val relayChunkBytes: Int = Protocol.RELAY_CHUNK_BYTES,
    val relayWindow: Int = Protocol.RELAY_WINDOW,
    val relayMaxStreamsPerFile: Int = Protocol.RELAY_MAX_STREAMS_PER_FILE,
    val relayMaxStreamsPerSession: Int = Protocol.RELAY_MAX_STREAMS_PER_SESSION,
    val relayMaxStreamsGlobal: Int = Protocol.RELAY_MAX_STREAMS_GLOBAL,
    val relayStreamStallTimeoutMillis: Long = Protocol.RELAY_STREAM_STALL_TIMEOUT_MILLIS,
    val discovery: DiscoveryConfig = DiscoveryConfig()
) {
    init {
        require(transferBufferBytes >= 4 * 1024) { "transferBufferBytes too small" }
        require(progressIntervalMillis >= 250L) { "progressIntervalMillis must keep UI updates <= 4/s" }
        require(offerTtlMillis in 1..maxOfferLifetimeMillis) { "offerTtlMillis out of range" }
        require(maxPendingDownloadRequests >= 1) { "maxPendingDownloadRequests must be positive" }
        require(downloadRequestPollMillis >= 10L) { "downloadRequestPollMillis too small" }
        require(relayChunkBytes in 4 * 1024..256 * 1024) { "relayChunkBytes out of range" }
        require(relayWindow == 1) { "relayWindow is fixed at 1 for the serial relay protocol" }
        require(relayMaxStreamsPerFile >= 1 && relayMaxStreamsPerSession >= 1 && relayMaxStreamsGlobal >= 1) {
            "relay stream limits must be positive"
        }
        require(relayStreamStallTimeoutMillis >= 1_000L) { "relayStreamStallTimeoutMillis too small" }
    }
}

sealed interface RemoteFilesOutcome {
    data class Success(val files: List<RemoteFileInfo>) : RemoteFilesOutcome
    data class Failed(val errorCode: com.fastlan.qingzhou.backend.protocol.ErrorCode?, val userMessage: String) :
        RemoteFilesOutcome
}
