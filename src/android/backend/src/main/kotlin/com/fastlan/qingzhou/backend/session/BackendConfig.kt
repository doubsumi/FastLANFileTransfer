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
    /** Shared progress snapshot period; 250 ms caps UI progress updates at 4 per second. */
    val progressIntervalMillis: Long = 250L,
    val maxFinishedTransferEntries: Int = 8,
    val maxOutgoingOffers: Int = 8,
    val httpConnectTimeoutMillis: Long = 5_000L,
    val httpSocketTimeoutMillis: Long = 60_000L,
    val httpJsonTimeoutMillis: Long = 10_000L,
    /** Maximum size of a single browser upload streamed into the receive directory. */
    val maxBrowserUploadBytes: Long = Protocol.MAX_BROWSER_UPLOAD_BYTES,
    val discovery: DiscoveryConfig = DiscoveryConfig()
) {
    init {
        require(transferBufferBytes >= 4 * 1024) { "transferBufferBytes too small" }
        require(progressIntervalMillis >= 250L) { "progressIntervalMillis must keep UI updates <= 4/s" }
        require(offerTtlMillis in 1..maxOfferLifetimeMillis) { "offerTtlMillis out of range" }
        require(maxBrowserUploadBytes > 0L) { "maxBrowserUploadBytes must be positive" }
    }
}

sealed interface RemoteFilesOutcome {
    data class Success(val files: List<RemoteFileInfo>) : RemoteFilesOutcome
    data class Failed(val errorCode: com.fastlan.qingzhou.backend.protocol.ErrorCode?, val userMessage: String) :
        RemoteFilesOutcome
}
