package com.fastlan.qingzhou.backend.model

import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.protocol.Protocol
import java.io.Closeable
import java.io.InputStream

enum class DevicePlatform(val wire: String) {
    WINDOWS("windows"),
    ANDROID("android");

    companion object {
        fun fromWire(value: String): DevicePlatform? = entries.firstOrNull { it.wire == value }
    }
}

/** Identity of this app instance. Generated fresh for every app process and kept in memory only. */
data class LocalDevice(
    val deviceId: String,
    val deviceName: String,
    val platform: DevicePlatform = DevicePlatform.ANDROID,
    val appVersion: String = Protocol.APP_VERSION
)

/** A device currently visible through UDP presence. Address always comes from the datagram source. */
data class DiscoveredDevice(
    val deviceId: String,
    val deviceName: String,
    val platform: DevicePlatform,
    val hostAddress: String,
    val httpPort: Int,
    val lastSeenEpochMillis: Long,
    val appVersion: String = ""
)

/** In-memory visibility of a published file. Switching it never touches the source file. */
enum class FileVisibility(val wire: String) {
    PRIVATE("private"),
    PUBLIC("public");

    companion object {
        fun fromWire(value: String): FileVisibility? = entries.firstOrNull { it.wire == value }
    }
}

/** Public metadata of a locally published file. Never contains a URI or filesystem path. */
data class SharedFileInfo(
    val fileId: String,
    val name: String,
    val sizeBytes: Long?,
    val modifiedAtEpochMillis: Long?,
    val visibility: FileVisibility = FileVisibility.PRIVATE
)

/** Metadata of a file published by a remote device as returned by GET /api/v1/files. */
data class RemoteFileInfo(
    val fileId: String,
    val name: String,
    val sizeBytes: Long?,
    val modifiedAtEpochMillis: Long? = null,
    val visibility: FileVisibility = FileVisibility.PUBLIC
)

/** An offer that has been accepted as metadata and is waiting for the local user to decide. */
data class IncomingOffer(
    val offerId: String,
    val sourceDeviceId: String,
    val sourceDeviceName: String,
    val fileId: String,
    val fileName: String,
    val fileSize: Long?,
    val expiresAtEpochMillis: Long,
    val sourceHttpPort: Int,
    val sourceAddress: String,
    val receivedAtEpochMillis: Long,
    val inviteToken: String
)

/** A peer's request to download one private file; the source device user must approve it. */
data class IncomingDownloadRequest(
    val requestId: String,
    val requesterDeviceId: String,
    val requesterDeviceName: String,
    val fileId: String,
    val fileName: String,
    val fileSize: Long?,
    val requesterAddress: String,
    val expiresAtEpochMillis: Long,
    val receivedAtEpochMillis: Long
)

sealed interface DownloadRequestCreateOutcome {
    data class Created(val requestId: String, val expiresAtEpochMillis: Long) : DownloadRequestCreateOutcome
    data class Failed(val errorCode: ErrorCode?, val userMessage: String) : DownloadRequestCreateOutcome
}

sealed interface DownloadRequestWaitOutcome {
    data class Approved(val inviteToken: String) : DownloadRequestWaitOutcome
    data object Rejected : DownloadRequestWaitOutcome
    data object Expired : DownloadRequestWaitOutcome
    data class Failed(val errorCode: ErrorCode?, val userMessage: String) : DownloadRequestWaitOutcome
}

enum class OutgoingOfferStatus { SENDING, WAITING_FOR_RECEIVER, EXPIRED, FAILED }

data class OutgoingOffer(
    val offerId: String,
    val targetDeviceId: String,
    val targetDeviceName: String,
    val targetHttpPort: Int,
    val fileId: String,
    val fileName: String,
    val fileSize: Long?,
    val expiresAtEpochMillis: Long,
    val status: OutgoingOfferStatus,
    val message: String? = null
)

enum class TransferDirection { SEND, RECEIVE }

enum class TransferPhase { CONNECTING, TRANSFERRING, COMPLETED, FAILED, CANCELLED }

/**
 * Snapshot of one transfer for rendering. Progress entries are published at most four times per
 * second; terminal entries are in-memory only and disappear when the app exits or goes offline.
 */
data class TransferSnapshot(
    val transferId: String,
    val direction: TransferDirection,
    val phase: TransferPhase,
    val fileName: String,
    val peerDeviceId: String?,
    val peerDeviceName: String,
    val bytesTransferred: Long,
    val totalBytes: Long?,
    val bytesPerSecond: Long,
    val errorCode: ErrorCode? = null,
    val userMessage: String? = null,
    val savedFileName: String? = null,
    val offerId: String? = null,
    val startedAtEpochMillis: Long,
    val finishedAtEpochMillis: Long? = null
) {
    val isActive: Boolean get() = phase == TransferPhase.CONNECTING || phase == TransferPhase.TRANSFERRING
}

sealed interface TransferOutcome {
    data class Completed(val transferId: String, val savedFileName: String, val bytes: Long) : TransferOutcome
    data class Cancelled(val transferId: String) : TransferOutcome
    data class Failed(
        val transferId: String?,
        val errorCode: ErrorCode,
        val userMessage: String
    ) : TransferOutcome
}

sealed interface OfferSendOutcome {
    data class Sent(val offerId: String, val expiresAtEpochMillis: Long) : OfferSendOutcome
    data class Failed(val errorCode: ErrorCode?, val userMessage: String) : OfferSendOutcome
}

enum class ServiceState { OFFLINE, STARTING, ONLINE, UNAVAILABLE }

data class BackendStatus(
    val state: ServiceState,
    val message: String? = null,
    val httpPort: Int? = null
)

/** Asynchronous events that are not represented by durable state (for transient UI feedback). */
sealed interface BackendEvent {
    data class IncomingOfferExpired(val offerId: String, val fileName: String) : BackendEvent
    data class OutgoingOfferExpired(val offerId: String, val fileName: String) : BackendEvent
}

/**
 * A locally published file. Only opened when a remote peer actually requests the content, and
 * never copied, moved or modified. [open] must return a fresh stream each time and throw
 * [ContentUnavailableException] when the source cannot be opened.
 */
interface FileContentSource {
    val fileId: String
    val name: String
    val sizeBytes: Long?
    val modifiedAtEpochMillis: Long?
    suspend fun open(): ContentStream
}

/** A directly readable content stream. Closing the wrapper releases every underlying handle. */
interface ContentStream : Closeable {
    val input: InputStream

    /** Exact number of bytes the stream will yield, or null when unknown (HTTP chunked). */
    val lengthBytes: Long?

    override fun close()
}

class ContentUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

class DestinationUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A committed or in-flight receive payload. Returns the final non-conflicting display name. */
interface PendingReceive {
    suspend fun write(buffer: ByteArray, offset: Int, length: Int)

    /** Finalizes this same payload (no copy): resolves a non-conflicting name, publishes it. */
    suspend fun commit(): String

    /** Removes the single unfinished payload. Must be idempotent. */
    suspend fun abort()

    /**
     * After [commit], exposes the committed payload as a readable source so a browser upload can
     * join the public channel without being copied again. Returns null when unsupported.
     */
    suspend fun committedSource(fileId: String): FileContentSource? = null
}

/**
 * Destination for received files. Android implements this with a single MediaStore.Downloads
 * pending item in Download/轻舟; the pure JVM tests use an in-memory fake.
 */
interface ReceiveStore {
    /** Creates exactly one unfinished payload for a download that is actually starting. */
    suspend fun createPending(desiredName: String): PendingReceive

    /** Removes leftover `.lanxfer-*.part` pending items owned by this app. Returns count removed. */
    suspend fun cleanupOrphanedPending(): Int
}

/** Optional diagnostic sink. Backends must never write diagnostics to disk. */
fun interface DiagnosticSink {
    fun log(message: String)

    companion object {
        val NONE: DiagnosticSink = DiagnosticSink { }
    }
}
