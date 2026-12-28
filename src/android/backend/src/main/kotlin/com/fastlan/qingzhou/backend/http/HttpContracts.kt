package com.fastlan.qingzhou.backend.http

/** Address of a peer's local HTTP service, always built from discovery's datagram source. */
data class HttpEndpoint(val hostAddress: String, val httpPort: Int) {
    val baseUrl: String get() = "http://$hostAddress:$httpPort"
}

/**
 * Receives streamed file bytes. The same [buffer] instance is passed for every chunk of a
 * download; implementations must consume it synchronously and never retain it.
 */
interface DownloadSink {
    suspend fun write(buffer: ByteArray, offset: Int, length: Int)

    /** Finalizes the payload and returns the final saved display name. */
    suspend fun complete(): String
}

data class DownloadedTransfer(
    val bytes: Long,
    val contentLength: Long?,
    val savedFileName: String
)
