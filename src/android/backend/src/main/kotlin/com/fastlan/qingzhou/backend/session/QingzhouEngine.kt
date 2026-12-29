package com.fastlan.qingzhou.backend.session

import com.fastlan.qingzhou.backend.http.DownloadedTransfer
import com.fastlan.qingzhou.backend.http.DownloadSink
import com.fastlan.qingzhou.backend.http.HttpEndpoint
import com.fastlan.qingzhou.backend.http.LanHttpClient
import com.fastlan.qingzhou.backend.http.LocalHttpServer
import com.fastlan.qingzhou.backend.model.BackendEvent
import com.fastlan.qingzhou.backend.model.BackendStatus
import com.fastlan.qingzhou.backend.model.ContentStream
import com.fastlan.qingzhou.backend.model.ContentUnavailableException
import com.fastlan.qingzhou.backend.model.DestinationUnavailableException
import com.fastlan.qingzhou.backend.model.DiagnosticSink
import com.fastlan.qingzhou.backend.model.DiscoveredDevice
import com.fastlan.qingzhou.backend.model.FileContentSource
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.IncomingOffer
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.model.OfferSendOutcome
import com.fastlan.qingzhou.backend.model.OutgoingOffer
import com.fastlan.qingzhou.backend.model.OutgoingOfferStatus
import com.fastlan.qingzhou.backend.model.PendingReceive
import com.fastlan.qingzhou.backend.model.ReceiveStore
import com.fastlan.qingzhou.backend.model.RemoteFileInfo
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.SharedFileInfo
import com.fastlan.qingzhou.backend.model.TransferDirection
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.model.TransferPhase
import com.fastlan.qingzhou.backend.model.TransferSnapshot
import com.fastlan.qingzhou.backend.net.DeviceDiscoveryService
import com.fastlan.qingzhou.backend.net.LanSubnetAccessPolicy
import com.fastlan.qingzhou.backend.net.NetworkEnvironment
import com.fastlan.qingzhou.backend.net.RemoteAccessPolicy
import com.fastlan.qingzhou.backend.net.SystemNetworkEnvironment
import com.fastlan.qingzhou.backend.net.UdpDiscoveryService
import com.fastlan.qingzhou.backend.protocol.ApiException
import com.fastlan.qingzhou.backend.protocol.DeviceInfoDto
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.protocol.IsoTime
import com.fastlan.qingzhou.backend.protocol.OfferAcceptedDto
import com.fastlan.qingzhou.backend.protocol.OfferRequestDto
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.protocol.UserMessages
import com.fastlan.qingzhou.backend.transfer.FileNamePolicy
import com.fastlan.qingzhou.backend.transfer.InviteCrypto
import com.fastlan.qingzhou.backend.transfer.TransferBoard
import com.fastlan.qingzhou.backend.transfer.TransferControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/** Progress-receiving sink that counts bytes and commits/aborts the single pending payload. */
private class ReceiveSink(
    private val control: TransferControl,
    private val pending: PendingReceive
) : DownloadSink {
    private val lock = Any()
    private var finished = false

    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
        pending.write(buffer, offset, length)
        control.addBytes(length)
    }

    override suspend fun complete(): String {
        val finalName = pending.commit()
        synchronized(lock) { finished = true }
        return finalName
    }

    suspend fun cancelIfNeeded() {
        val shouldAbort = synchronized(lock) {
            if (finished) false else {
                finished = true
                true
            }
        }
        if (shouldAbort) pending.abort()
    }
}

/** Tracks one in-flight transfer for cancellation and cleanup. */
internal class ActiveHandle(
    val transferId: String,
    val control: TransferControl,
    val pairHost: String,
    val direction: TransferDirection
) {
    @Volatile
    var job: Job? = null

    @Volatile
    var cancelledByCaller: Boolean = false

    /** Closes a blocking source stream so a cancelled upload stops reading immediately. */
    @Volatile
    var abortAction: (() -> Unit)? = null
}

/** An upload that reserved the device pair and opened its source stream, ready to stream bytes. */
class PreparedUpload internal constructor(
    internal val handle: ActiveHandle,
    internal val stream: ContentStream,
    val contentLength: Long?,
    val fileName: String
)

/**
 * In-memory orchestration of the Android LAN transfer backend.
 *
 * Owns no files: published entries reference caller-provided [FileContentSource]s, received bytes
 * go through [ReceiveStore], and every device/offer/transfer fact lives only in memory.
 * Android-specific APIs are injected, so the whole engine runs unmodified on the JVM for tests.
 */
class QingzhouEngine(
    val localDevice: LocalDevice,
    private val receiveStore: ReceiveStore,
    /** Separate store for browser-uploaded public-channel files; never the published list. */
    private val publicUploadStore: ReceiveStore = receiveStore,
    private val networkEnvironment: NetworkEnvironment = SystemNetworkEnvironment(),
    private val config: BackendConfig = BackendConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val diagnostics: DiagnosticSink = DiagnosticSink.NONE,
    private val randomId: () -> String = { UUID.randomUUID().toString() },
    /** Test/DI hook. Production uses the subnets of the active LAN interfaces. */
    private val accessPolicyOverride: RemoteAccessPolicy? = null,
    private val discovery: DeviceDiscoveryService = UdpDiscoveryService(
        localDevice, networkEnvironment, config.discovery, clock, diagnostics
    )
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val httpClient = LanHttpClient(
        bufferBytes = config.transferBufferBytes,
        connectTimeoutMillis = config.httpConnectTimeoutMillis,
        socketTimeoutMillis = config.httpSocketTimeoutMillis,
        jsonTimeoutMillis = config.httpJsonTimeoutMillis,
        diagnostics = diagnostics
    )
    private val board = TransferBoard(clock, scope, config.progressIntervalMillis, config.maxFinishedTransferEntries)
    private val lifecycleMutex = Mutex()

    private val _status = MutableStateFlow(BackendStatus(ServiceState.OFFLINE))
    val status: StateFlow<BackendStatus> = _status.asStateFlow()

    val nearbyDevices: StateFlow<List<DiscoveredDevice>> get() = discovery.devices

    private class PublishedEntry(val source: FileContentSource, @Volatile var visibility: FileVisibility)

    private val publishedLock = Any()
    private val sources = LinkedHashMap<String, PublishedEntry>()
    private val _publishedFiles = MutableStateFlow<List<SharedFileInfo>>(emptyList())
    val publishedFiles: StateFlow<List<SharedFileInfo>> = _publishedFiles.asStateFlow()

    private val publicUploadLock = Any()
    private val publicUploadSources = LinkedHashMap<String, FileContentSource>()
    private val _publicUploads = MutableStateFlow<List<SharedFileInfo>>(emptyList())

    private data class Invite(val fileId: String, val targetAddress: String, val expiresAtEpochMillis: Long)

    private val inviteLock = Any()
    private val invites = HashMap<String, Invite>()

    private fun pruneInvitesLocked(now: Long) {
        val iterator = invites.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtEpochMillis < now) iterator.remove()
        }
    }

    /** Browser-uploaded files: exposed only on the public channel, never in the published list. */
    val publicUploads: StateFlow<List<SharedFileInfo>> = _publicUploads.asStateFlow()

    private fun publicUploadSnapshotLocked() {
        _publicUploads.value = publicUploadSources.values.map { source ->
            SharedFileInfo(
                fileId = source.fileId,
                name = FileNamePolicy.sanitize(source.name),
                sizeBytes = source.sizeBytes?.takeIf { it >= 0 },
                modifiedAtEpochMillis = source.modifiedAtEpochMillis,
                visibility = FileVisibility.PUBLIC
            )
        }
    }

    /** All local files shown on the public channel: public published files plus browser uploads. */
    fun publicChannelFiles(): List<SharedFileInfo> =
        _publishedFiles.value.filter { it.visibility == FileVisibility.PUBLIC } + _publicUploads.value

    private val offerLock = Any()
    private val pendingOffers = LinkedHashMap<String, IncomingOffer>()
    private val offerHistory = LinkedHashMap<String, IncomingOfferState>()
    private val _incomingOffers = MutableStateFlow<List<IncomingOffer>>(emptyList())
    val incomingOffers: StateFlow<List<IncomingOffer>> = _incomingOffers.asStateFlow()

    private val _outgoingOffers = MutableStateFlow<List<OutgoingOffer>>(emptyList())
    val outgoingOffers: StateFlow<List<OutgoingOffer>> = _outgoingOffers.asStateFlow()

    private val _events = MutableSharedFlow<BackendEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<BackendEvent> = _events.asSharedFlow()

    val transfers: StateFlow<List<TransferSnapshot>> get() = board.transfers

    private val pairsLock = Any()
    private val activePairs = HashMap<String, String>() // host address -> transferId

    private val handlesLock = Any()
    private val handles = HashMap<String, ActiveHandle>()

    private class BrowserUploadHandle {
        @Volatile
        var aborted = false

        @Volatile
        var pending: PendingReceive? = null
    }

    private val browserUploadsLock = Any()
    private val browserUploads = HashSet<BrowserUploadHandle>()

    @Volatile
    private var server: LocalHttpServer? = null

    @Volatile
    private var boundPort: Int = -1

    /** Last bound port kept across foreground restarts so a copied browser link stays valid. */
    private var lastBoundPort: Int = 0

    @Volatile
    private var boundHost: String? = null

    @Volatile
    private var orphanCleanupDone = false

    private enum class IncomingOfferState { WAITING_FOR_USER, ACCEPTED, REJECTED, EXPIRED }

    private companion object {
        /** IPv4 wildcard listen address for the LAN HTTP server. */
        const val WILDCARD_BIND_HOST = "0.0.0.0"
    }

    init {
        scope.launch {
            while (isActive) {
                delay(config.offerSweepIntervalMillis)
                sweepOffers()
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Publishing (Android is the sender)
    // ---------------------------------------------------------------------------------------------

    /**
     * Registers a source in the in-memory share list. Nothing is opened, copied or touched on disk.
     * New entries start private unless explicitly made public for the public channel.
     */
    fun publish(source: FileContentSource, visibility: FileVisibility = FileVisibility.PRIVATE): SharedFileInfo {
        val info = SharedFileInfo(
            fileId = source.fileId,
            name = FileNamePolicy.sanitize(source.name),
            sizeBytes = source.sizeBytes?.takeIf { it >= 0 },
            modifiedAtEpochMillis = source.modifiedAtEpochMillis,
            visibility = visibility
        )
        synchronized(publishedLock) {
            require(info.fileId.isNotBlank()) { "fileId must not be blank" }
            require(!sources.containsKey(info.fileId)) { "duplicate fileId" }
            sources[info.fileId] = PublishedEntry(source, visibility)
            publishSnapshotLocked()
        }
        return info
    }

    /** Switches private/public visibility in memory only; the source file is never touched. */
    fun setVisibility(fileId: String, visibility: FileVisibility): Boolean {
        val changed: Boolean
        synchronized(publishedLock) {
            val entry = sources[fileId] ?: return false
            changed = entry.visibility != visibility
            entry.visibility = visibility
            if (changed) publishSnapshotLocked()
        }
        return changed
    }

    /** Removes only the in-memory registration; the source file is never deleted or modified. */
    fun unpublish(fileId: String): Boolean {
        val removed: Boolean
        synchronized(publishedLock) {
            removed = sources.remove(fileId) != null
            if (removed) publishSnapshotLocked()
        }
        return removed
    }

    private fun publishSnapshotLocked() {
        _publishedFiles.value = sources.values.map { entry ->
            val source = entry.source
            SharedFileInfo(
                fileId = source.fileId,
                name = FileNamePolicy.sanitize(source.name),
                sizeBytes = source.sizeBytes?.takeIf { it >= 0 },
                modifiedAtEpochMillis = source.modifiedAtEpochMillis,
                visibility = entry.visibility
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Foreground / background lifecycle
    // ---------------------------------------------------------------------------------------------

    fun isOnline(): Boolean = _status.value.state == ServiceState.ONLINE

    /** Browser entry URL for the public channel while online, otherwise null. Memory-only. */
    fun browserUrl(): String? {
        if (_status.value.state != ServiceState.ONLINE) return null
        val host = boundHost ?: return null
        val port = boundedPortOrNull() ?: return null
        return "http://$host:$port/web/"
    }

    private fun boundedPortOrNull(): Int? = boundPort.takeIf { it in 1..65535 }

    /** Lists the files a remote peer exposes on its public channel. */
    suspend fun listRemotePublicFiles(deviceId: String): RemoteFilesOutcome {
        if (_status.value.state != ServiceState.ONLINE) {
            return RemoteFilesOutcome.Failed(ErrorCode.DEVICE_OFFLINE, UserMessages.SELF_OFFLINE)
        }
        val device = discovery.devices.value.firstOrNull { it.deviceId == deviceId }
            ?: return RemoteFilesOutcome.Failed(ErrorCode.DEVICE_OFFLINE, UserMessages.PEER_OFFLINE)
        return try {
            RemoteFilesOutcome.Success(httpClient.listFiles(HttpEndpoint(device.hostAddress, device.httpPort), publicOnly = true))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            RemoteFilesOutcome.Failed(e.errorCode, e.userMessage)
        } catch (e: Exception) {
            RemoteFilesOutcome.Failed(ErrorCode.INTERNAL_ERROR, UserMessages.CONNECT_FAILED)
        }
    }

    /**
     * Starts the HTTP server on the primary private LAN address and begins presence broadcasts.
     * The previously bound port is reused across foreground restarts (falling back to an
     * OS-assigned port if it is busy), so a browser link copied before a picker/background pause
     * remains valid after the app returns to the foreground. Also performs the once-per-process
     * cleanup of orphaned pending receive payloads. Safe to call repeatedly; failures are reported
     * through [status].
     */
    suspend fun startForeground() {
        lifecycleMutex.withLock {
            val state = _status.value.state
            if (state == ServiceState.ONLINE || state == ServiceState.STARTING) return
            _status.value = BackendStatus(ServiceState.STARTING)

            if (!orphanCleanupDone) {
                orphanCleanupDone = true
                try {
                    val removed = receiveStore.cleanupOrphanedPending()
                    if (removed > 0) diagnostics.log("cleaned $removed orphaned pending receives")
                } catch (e: Exception) {
                    diagnostics.log("pending receive cleanup failed: ${e.javaClass.simpleName}")
                }
                if (publicUploadStore !== receiveStore) {
                    try {
                        val removedUploads = publicUploadStore.cleanupOrphanedPending()
                        if (removedUploads > 0) diagnostics.log("cleaned $removedUploads orphaned public uploads")
                    } catch (e: Exception) {
                        diagnostics.log("public upload cleanup failed: ${e.javaClass.simpleName}")
                    }
                }
            }

            val networks = try {
                networkEnvironment.activeLanInterfaces()
            } catch (e: Exception) {
                diagnostics.log("network enumeration failed: ${e.javaClass.simpleName}")
                emptyList()
            }
            if (networks.isEmpty()) {
                _status.value = BackendStatus(ServiceState.UNAVAILABLE, UserMessages.NO_LAN_NETWORK)
                return
            }
            val bindInterface = networks.first()
            val policy = accessPolicyOverride ?: LanSubnetAccessPolicy(networks)

            var newServer: LocalHttpServer? = null
            var lastStartError: Exception? = null
            val candidatePorts = if (lastBoundPort in 1..65535) listOf(lastBoundPort, 0) else listOf(0)
            for (candidatePort in candidatePorts) {
                val candidate = LocalHttpServer(
                    backend = this,
                    accessPolicy = policy,
                    // Wildcard listen covers every active private LAN interface at once (Wi-Fi,
                    // hotspot, USB tethering). Source addresses are still checked by [policy].
                    bindHost = WILDCARD_BIND_HOST,
                    port = candidatePort,
                    diagnostics = diagnostics
                )
                try {
                    candidate.start()
                    newServer = candidate
                    break
                } catch (e: Exception) {
                    lastStartError = e
                    diagnostics.log("http server start failed on port $candidatePort: ${e.javaClass.simpleName}: ${e.message}")
                    runCatching { candidate.stop() }
                }
            }
            val startedServer = newServer
            if (startedServer == null) {
                diagnostics.log("http server unavailable: ${lastStartError?.javaClass?.simpleName}")
                _status.value = BackendStatus(ServiceState.UNAVAILABLE, UserMessages.SERVICE_START_FAILED)
                return
            }
            try {
                discovery.start(startedServer.boundPort)
            } catch (e: Exception) {
                diagnostics.log("discovery start failed: ${e.javaClass.simpleName}: ${e.message}")
                runCatching { startedServer.stop() }
                _status.value = BackendStatus(ServiceState.UNAVAILABLE, UserMessages.DISCOVERY_START_FAILED)
                return
            }
            server = startedServer
            boundPort = startedServer.boundPort
            lastBoundPort = startedServer.boundPort
            boundHost = bindInterface.hostAddress
            _status.value = BackendStatus(ServiceState.ONLINE, null, startedServer.boundPort)
        }
    }

    /**
     * Android left the foreground: stops presence immediately, refuses/aborts all requests,
     * cancels every active transfer and deletes its unfinished payload, and expires all offers.
     */
    suspend fun stopToBackground() {
        lifecycleMutex.withLock {
            _status.value = BackendStatus(ServiceState.OFFLINE)
            runCatching { discovery.stop() }
                .onFailure { diagnostics.log("discovery stop failed: ${it.javaClass.simpleName}") }

            cancelAllHandles()
            abortBrowserUploads()
            // Browser uploads live only for the sharing session; stopping sharing removes them all.
            // Only the dedicated public-upload store is touched; a shared fallback receive store
            // keeps its user downloads intact.
            if (publicUploadStore !== receiveStore) {
                runCatching { publicUploadStore.cleanupOrphanedPending() }
                    .onFailure { diagnostics.log("public upload cleanup failed: ${it.javaClass.simpleName}") }
            }
            synchronized(publicUploadLock) {
                publicUploadSources.clear()
                publicUploadSnapshotLocked()
            }

            val currentServer = server
            server = null
            boundPort = -1
            boundHost = null
            if (currentServer != null) {
                runCatching { currentServer.stop() }
                    .onFailure { diagnostics.log("http server stop failed: ${it.javaClass.simpleName}") }
            }

            waitForNoActiveHandles(3_000)

            val expiredIncoming = expireOffersForShutdown()
            expiredIncoming.forEach { _events.tryEmit(BackendEvent.IncomingOfferExpired(it.offerId, it.fileName)) }
            board.clearFinished()
            _status.value = BackendStatus(ServiceState.OFFLINE)
        }
    }

    /** Releases HTTP client resources and background loops. Call once when the process ends. */
    suspend fun shutdown() {
        stopToBackground()
        httpClient.close()
        scope.cancel()
    }

    // ---------------------------------------------------------------------------------------------
    // Offers (incoming)
    // ---------------------------------------------------------------------------------------------

    /**
     * Validates and stores an incoming offer. Returns the protocol acknowledgement; the user is
     * prompted via [incomingOffers] and no file content is read until [acceptOffer].
     */
    internal fun registerIncomingOffer(dto: OfferRequestDto, remoteAddress: String): OfferAcceptedDto {
        val now = clock()
        if (!isValidIdentifier(dto.offerId) || !isValidIdentifier(dto.sourceDeviceId) || !isValidIdentifier(dto.fileId)) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
        }
        val sourceName = dto.sourceDeviceName.trim()
        if (sourceName.isEmpty() || sourceName.length > Protocol.MAX_DEVICE_NAME_LENGTH) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
        }
        if (dto.fileName.isBlank() || dto.fileName.length > 512) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
        }
        val fileSize = dto.fileSize
        if (fileSize != null && fileSize < 0) throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
        val expiresAt = IsoTime.parseToMillis(dto.expiresAt) ?: throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
        val sourcePort = dto.sourceHttpPort ?: throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
        if (sourcePort !in 1..65535) throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
        if (!InviteCrypto.isValidToken(dto.inviteToken)) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
        }
        val fileName = FileNamePolicy.sanitize(dto.fileName)

        synchronized(offerLock) {
            val state = _status.value.state
            if (state != ServiceState.ONLINE) {
                throw if (state == ServiceState.OFFLINE) {
                    ApiException(ErrorCode.DEVICE_OFFLINE)
                } else {
                    ApiException(ErrorCode.SERVICE_UNAVAILABLE)
                }
            }
            if (offerHistory.containsKey(dto.offerId)) {
                throw ApiException(ErrorCode.DUPLICATE_OFFER)
            }
            val device = discovery.devices.value.firstOrNull { it.deviceId == dto.sourceDeviceId }
                ?: throw ApiException(ErrorCode.DEVICE_OFFLINE, "发送方已离线")
            if (device.platform.wire != "windows" && device.platform.wire != "android") {
                throw ApiException(ErrorCode.UNSUPPORTED_PROTOCOL)
            }
            if (sourcePort != device.httpPort) {
                throw ApiException(ErrorCode.INVALID_REQUEST, "邀请内容无效")
            }
            if (expiresAt <= now) {
                putOfferHistoryLocked(dto.offerId, IncomingOfferState.EXPIRED)
                throw ApiException(ErrorCode.OFFER_EXPIRED)
            }
            if (expiresAt - now > config.maxOfferLifetimeMillis) {
                throw ApiException(ErrorCode.INVALID_REQUEST, "邀请有效期过长")
            }
            if (pendingOffers.size >= config.maxPendingOffers) {
                throw ApiException(ErrorCode.SERVICE_UNAVAILABLE, "待处理邀请过多，请稍后重试")
            }
            val offer = IncomingOffer(
                offerId = dto.offerId,
                sourceDeviceId = dto.sourceDeviceId,
                sourceDeviceName = sourceName,
                fileId = dto.fileId,
                fileName = fileName,
                fileSize = fileSize,
                expiresAtEpochMillis = expiresAt,
                sourceHttpPort = sourcePort,
                sourceAddress = remoteAddress,
                receivedAtEpochMillis = now,
                inviteToken = dto.inviteToken
            )
            pendingOffers[dto.offerId] = offer
            putOfferHistoryLocked(dto.offerId, IncomingOfferState.WAITING_FOR_USER)
            _incomingOffers.value = pendingOffers.values.toList()
        }
        return OfferAcceptedDto(dto.offerId, "accepted")
    }

    /**
     * User pressed "接收": starts the download from the offer's sender. No bytes were requested
     * before this call. The offer is consumed even if the download then fails.
     */
    suspend fun acceptOffer(offerId: String): TransferOutcome {
        var offerToDownload: IncomingOffer? = null
        var expiredOffer: IncomingOffer? = null
        var failure: TransferOutcome.Failed? = null
        synchronized(offerLock) {
            val pending = pendingOffers[offerId]
            if (pending == null) {
                failure = when (offerHistory[offerId]) {
                    IncomingOfferState.EXPIRED ->
                        TransferOutcome.Failed(null, ErrorCode.OFFER_EXPIRED, UserMessages.OFFER_EXPIRED)
                    IncomingOfferState.ACCEPTED ->
                        TransferOutcome.Failed(null, ErrorCode.DUPLICATE_OFFER, "该接收通知已处理")
                    IncomingOfferState.REJECTED ->
                        TransferOutcome.Failed(null, ErrorCode.INVALID_REQUEST, "该接收通知已拒绝")
                    else -> TransferOutcome.Failed(null, ErrorCode.INVALID_REQUEST, "邀请已失效")
                }
            } else if (_status.value.state != ServiceState.ONLINE) {
                failure = TransferOutcome.Failed(null, ErrorCode.DEVICE_OFFLINE, UserMessages.SELF_OFFLINE)
            } else {
                val now = clock()
                val device = discovery.devices.value.firstOrNull {
                    it.deviceId == pending.sourceDeviceId && it.httpPort == pending.sourceHttpPort
                }
                if (pending.expiresAtEpochMillis <= now || device == null) {
                    pendingOffers.remove(offerId)
                    putOfferHistoryLocked(offerId, IncomingOfferState.EXPIRED)
                    _incomingOffers.value = pendingOffers.values.toList()
                    expiredOffer = pending
                    failure = TransferOutcome.Failed(
                        null,
                        ErrorCode.OFFER_EXPIRED,
                        if (device == null) "对方已离线，邀请已失效" else UserMessages.OFFER_EXPIRED
                    )
                } else {
                    pendingOffers.remove(offerId)
                    putOfferHistoryLocked(offerId, IncomingOfferState.ACCEPTED)
                    _incomingOffers.value = pendingOffers.values.toList()
                    offerToDownload = pending
                }
            }
        }
        expiredOffer?.let { _events.tryEmit(BackendEvent.IncomingOfferExpired(it.offerId, it.fileName)) }
        val pendingFailure = failure
        if (pendingFailure != null) return pendingFailure
        val offer = offerToDownload ?: return TransferOutcome.Failed(null, ErrorCode.INVALID_REQUEST, "邀请已失效")
        return downloadRemoteFile(
            offer.sourceDeviceId,
            offer.fileId,
            offer.fileName,
            offer.fileSize,
            offer.offerId,
            inviteToken = offer.inviteToken
        )
    }

    /** User pressed "拒绝": closes the offer without any content request. */
    fun rejectOffer(offerId: String): Boolean {
        synchronized(offerLock) {
            val removed = pendingOffers.remove(offerId) ?: return false
            putOfferHistoryLocked(offerId, IncomingOfferState.REJECTED)
            _incomingOffers.value = pendingOffers.values.toList()
            return true
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Offers (outgoing) and remote browsing
    // ---------------------------------------------------------------------------------------------

    /** Sends a directed receive invitation for a locally published file and tracks its state. */
    suspend fun sendOffer(deviceId: String, fileId: String): OfferSendOutcome {
        if (_status.value.state != ServiceState.ONLINE) {
            return OfferSendOutcome.Failed(ErrorCode.DEVICE_OFFLINE, UserMessages.SELF_OFFLINE)
        }
        val port = boundPort
        if (port !in 1..65535) {
            return OfferSendOutcome.Failed(ErrorCode.DEVICE_OFFLINE, UserMessages.SELF_OFFLINE)
        }
        val file = _publishedFiles.value.firstOrNull { it.fileId == fileId }
            ?: return OfferSendOutcome.Failed(ErrorCode.FILE_NOT_FOUND, "请先选择要发送的文件")
        val device = discovery.devices.value.firstOrNull { it.deviceId == deviceId }
            ?: return OfferSendOutcome.Failed(ErrorCode.DEVICE_OFFLINE, UserMessages.PEER_OFFLINE)

        val offerId = randomId()
        val expiresAt = clock() + config.offerTtlMillis
        val inviteToken = InviteCrypto.newToken()
        synchronized(inviteLock) {
            pruneInvitesLocked(clock())
            invites[inviteToken] = Invite(file.fileId, device.hostAddress, expiresAt)
        }
        val outgoing = OutgoingOffer(
            offerId = offerId,
            targetDeviceId = device.deviceId,
            targetDeviceName = device.deviceName,
            targetHttpPort = device.httpPort,
            fileId = file.fileId,
            fileName = file.name,
            fileSize = file.sizeBytes,
            expiresAtEpochMillis = expiresAt,
            status = OutgoingOfferStatus.SENDING
        )
        addOutgoing(outgoing)
        val dto = OfferRequestDto(
            offerId = offerId,
            sourceDeviceId = localDevice.deviceId,
            sourceDeviceName = localDevice.deviceName,
            fileId = file.fileId,
            fileName = file.name,
            fileSize = file.sizeBytes,
            expiresAt = IsoTime.format(expiresAt),
            sourceHttpPort = port,
            inviteToken = inviteToken
        )
        try {
            httpClient.sendOffer(HttpEndpoint(device.hostAddress, device.httpPort), dto)
        } catch (e: CancellationException) {
            removeInvite(inviteToken)
            updateOutgoing(offerId, OutgoingOfferStatus.FAILED, "发送已取消")
            throw e
        } catch (e: ApiException) {
            removeInvite(inviteToken)
            val message = when {
                e.errorCode == ErrorCode.INTERNAL_ERROR && e.userMessage == UserMessages.CONNECT_FAILED ->
                    UserMessages.OFFER_SEND_FAILED
                else -> e.userMessage
            }
            updateOutgoing(offerId, OutgoingOfferStatus.FAILED, message)
            return OfferSendOutcome.Failed(e.errorCode, message)
        } catch (e: Exception) {
            removeInvite(inviteToken)
            updateOutgoing(offerId, OutgoingOfferStatus.FAILED, UserMessages.OFFER_SEND_FAILED)
            return OfferSendOutcome.Failed(ErrorCode.INTERNAL_ERROR, UserMessages.OFFER_SEND_FAILED)
        }
        val stillSending = synchronized(offerLock) {
            val entry = _outgoingOffers.value.firstOrNull { it.offerId == offerId }
            if (entry != null && entry.status == OutgoingOfferStatus.SENDING) {
                replaceOutgoingLocked(offerId, entry.copy(status = OutgoingOfferStatus.WAITING_FOR_RECEIVER, message = null))
                true
            } else false
        }
        if (!stillSending) {
            removeInvite(inviteToken)
            return OfferSendOutcome.Failed(ErrorCode.OFFER_EXPIRED, "邀请已失效")
        }
        return OfferSendOutcome.Sent(offerId, expiresAt)
    }

    private fun removeInvite(token: String) {
        synchronized(inviteLock) { invites.remove(token) }
    }

    /** Lists files published by a currently online peer. */
    suspend fun listRemoteFiles(deviceId: String): RemoteFilesOutcome {
        if (_status.value.state != ServiceState.ONLINE) {
            return RemoteFilesOutcome.Failed(ErrorCode.DEVICE_OFFLINE, UserMessages.SELF_OFFLINE)
        }
        val device = discovery.devices.value.firstOrNull { it.deviceId == deviceId }
            ?: return RemoteFilesOutcome.Failed(ErrorCode.DEVICE_OFFLINE, UserMessages.PEER_OFFLINE)
        return try {
            RemoteFilesOutcome.Success(httpClient.listFiles(HttpEndpoint(device.hostAddress, device.httpPort)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            RemoteFilesOutcome.Failed(e.errorCode, e.userMessage)
        } catch (e: Exception) {
            RemoteFilesOutcome.Failed(ErrorCode.INTERNAL_ERROR, UserMessages.CONNECT_FAILED)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Downloading (Android is the receiver)
    // ---------------------------------------------------------------------------------------------

    /**
     * Downloads a published file or an accepted offer into [receiveStore].
     *
     * The single pending payload is created only after the peer answered 200 with valid headers.
     * On any failure, cancellation or background switch the payload is removed and a terminal
     * [TransferSnapshot] carries the user-facing explanation.
     */
    suspend fun downloadRemoteFile(
        deviceId: String,
        fileId: String,
        fileName: String,
        fileSize: Long?,
        offerId: String? = null,
        publicContent: Boolean = false,
        inviteToken: String? = null
    ): TransferOutcome {
        val state = _status.value.state
        if (state != ServiceState.ONLINE) {
            return if (state == ServiceState.OFFLINE) {
                TransferOutcome.Failed(null, ErrorCode.DEVICE_OFFLINE, UserMessages.SELF_OFFLINE)
            } else {
                TransferOutcome.Failed(null, ErrorCode.SERVICE_UNAVAILABLE, UserMessages.SERVICE_START_FAILED)
            }
        }
        if (fileId.isBlank()) {
            return TransferOutcome.Failed(null, ErrorCode.FILE_NOT_FOUND, UserMessages.SOURCE_UNAVAILABLE)
        }
        val device = discovery.devices.value.firstOrNull { it.deviceId == deviceId }
            ?: return TransferOutcome.Failed(null, ErrorCode.DEVICE_OFFLINE, UserMessages.PEER_OFFLINE)
        val safeName = FileNamePolicy.sanitize(fileName)
        val transferId = randomId()
        val host = device.hostAddress
        if (!acquirePair(host, transferId)) {
            return TransferOutcome.Failed(null, ErrorCode.TRANSFER_IN_PROGRESS, UserMessages.TRANSFER_IN_PROGRESS)
        }

        val control: TransferControl
        val handle: ActiveHandle
        try {
            control = board.begin(
                transferId = transferId,
                direction = TransferDirection.RECEIVE,
                fileName = safeName,
                peerDeviceId = device.deviceId,
                peerDeviceName = device.deviceName,
                totalBytes = fileSize?.takeIf { it >= 0 },
                offerId = offerId
            )
            handle = ActiveHandle(transferId, control, host, TransferDirection.RECEIVE)
            registerHandle(handle)
        } catch (e: Throwable) {
            releasePair(host, transferId)
            throw e
        }

        var receiveSink: ReceiveSink? = null
        var terminalRecorded = false
        var outcome: TransferOutcome? = null
        try {
            // The HTTP stream runs in a child task so cancelTransfer can abort just this transfer
            // without cancelling the coroutine that awaits downloadRemoteFile().
            val result = coroutineScope {
                val task: Deferred<DownloadedTransfer> = async {
                    httpClient.download(
                        endpoint = HttpEndpoint(device.hostAddress, device.httpPort),
                        fileId = fileId,
                        publicContent = publicContent,
                        inviteToken = inviteToken,
                        createSink = { contentLength ->
                            control.updateTotalBytes(contentLength)
                            val pending = try {
                                receiveStore.createPending(safeName)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: DestinationUnavailableException) {
                                throw e
                            } catch (e: Exception) {
                                throw DestinationUnavailableException("cannot create pending receive payload", e)
                            }
                            ReceiveSink(control, pending).also { receiveSink = it }
                        }
                    )
                }
                handle.job = task
                if (handle.cancelledByCaller) task.cancel()
                task.await()
            }
            board.complete(control, result.savedFileName)
            terminalRecorded = true
            outcome = TransferOutcome.Completed(transferId, result.savedFileName, result.bytes)
        } catch (e: CancellationException) {
            if (handle.cancelledByCaller) {
                withContext(NonCancellable) {
                    board.cancel(control, UserMessages.TRANSFER_CANCELLED)
                    terminalRecorded = true
                }
                outcome = TransferOutcome.Cancelled(transferId)
            } else {
                throw e
            }
        } catch (e: TimeoutCancellationException) {
            val (code, message) = failureFor(e)
            withContext(NonCancellable) {
                board.fail(control, code, message)
                terminalRecorded = true
            }
            outcome = TransferOutcome.Failed(transferId, code, message)
        } catch (e: Throwable) {
            val (code, message) = failureFor(e)
            withContext(NonCancellable) {
                board.fail(control, code, message)
                terminalRecorded = true
            }
            outcome = TransferOutcome.Failed(transferId, code, message)
        } finally {
            withContext(NonCancellable) {
                val sink = receiveSink
                if (sink != null && outcome !is TransferOutcome.Completed) {
                    try {
                        sink.cancelIfNeeded()
                    } catch (e: Exception) {
                        diagnostics.log("pending receive cleanup failed: ${e.javaClass.simpleName}")
                    }
                }
                if (!terminalRecorded) {
                    board.cancel(control, UserMessages.TRANSFER_CANCELLED)
                }
                releasePair(host, transferId)
                unregisterHandle(handle)
            }
        }
        val result = outcome ?: return TransferOutcome.Failed(transferId, ErrorCode.INTERNAL_ERROR, UserMessages.TRANSFER_FAILED)
        return result
    }

    /**
     * Receives one browser-uploaded file into the dedicated [publicUploadStore] (never the user's
     * receive directory or the published list), commits it, then registers it as a public-channel
     * only entry. [read] fills the supplied buffer and returns the byte count, 0 when no byte is
     * currently available, or -1 at EOF. [declaredLength] is the HTTP Content-Length when known.
     */
    suspend fun acceptBrowserUpload(
        desiredName: String,
        declaredLength: Long?,
        read: suspend (buffer: ByteArray) -> Int
    ): SharedFileInfo {
        val state = _status.value.state
        if (state != ServiceState.ONLINE) {
            throw if (state == ServiceState.OFFLINE) {
                ApiException(ErrorCode.DEVICE_OFFLINE)
            } else {
                ApiException(ErrorCode.SERVICE_UNAVAILABLE)
            }
        }
        val rawName = desiredName.trim()
        if (rawName.isEmpty() || rawName.length > Protocol.MAX_UPLOAD_HEADER_CHARS) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "文件名无效")
        }
        if (declaredLength != null && declaredLength < 0L) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "请求内容无效")
        }
        val safeName = FileNamePolicy.sanitize(rawName)
        val handle = BrowserUploadHandle()
        synchronized(browserUploadsLock) { browserUploads += handle }
        var pending: PendingReceive? = null
        var committed = false
        try {
            if (handle.aborted) throw CancellationException("service stopped")
            val created = try {
                publicUploadStore.createPending(safeName)
            } catch (e: DestinationUnavailableException) {
                throw e
            } catch (e: Exception) {
                throw DestinationUnavailableException("cannot create pending upload payload", e)
            }
            pending = created
            handle.pending = created
            if (handle.aborted) throw CancellationException("service stopped")

            val buffer = ByteArray(config.transferBufferBytes)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                if (handle.aborted || _status.value.state != ServiceState.ONLINE) {
                    throw CancellationException("service stopped")
                }
                val count = try {
                    read(buffer)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    throw ApiException(ErrorCode.INVALID_REQUEST, "上传中断，文件未保存", cause = e)
                }
                if (count == -1) break
                if (count == 0) continue
                if (count < 0 || count > buffer.size) {
                    throw ApiException(ErrorCode.INTERNAL_ERROR, "上传数据异常")
                }
                if (declaredLength != null && total + count > declaredLength) {
                    throw ApiException(ErrorCode.INVALID_REQUEST, "上传内容与声明长度不一致")
                }
                created.write(buffer, 0, count)
                total += count
            }
            if (declaredLength != null && total != declaredLength) {
                throw ApiException(ErrorCode.INVALID_REQUEST, "上传中断，文件未保存")
            }
            if (handle.aborted) throw CancellationException("service stopped")
            created.commit()
            committed = true
            val fileId = randomId()
            val source = try {
                created.committedSource(fileId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: throw ApiException(ErrorCode.INTERNAL_ERROR, "上传文件无法加入公共频道")
            if (handle.aborted || _status.value.state != ServiceState.ONLINE) {
                throw CancellationException("service stopped")
            }
            val info = SharedFileInfo(
                fileId = fileId,
                name = FileNamePolicy.sanitize(source.name),
                sizeBytes = source.sizeBytes?.takeIf { it >= 0 },
                modifiedAtEpochMillis = source.modifiedAtEpochMillis,
                visibility = FileVisibility.PUBLIC
            )
            synchronized(publicUploadLock) {
                publicUploadSources[fileId] = source
                publicUploadSnapshotLocked()
            }
            return info
        } catch (e: ApiException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: DestinationUnavailableException) {
            if (handle.aborted) throw CancellationException("service stopped")
            diagnostics.log("browser upload write failed: ${e.javaClass.simpleName}")
            throw ApiException(ErrorCode.DESTINATION_UNAVAILABLE, UserMessages.DESTINATION_UNAVAILABLE, cause = e)
        } catch (e: IOException) {
            if (handle.aborted) throw CancellationException("service stopped")
            throw ApiException(ErrorCode.INVALID_REQUEST, "上传中断，文件未保存", cause = e)
        } catch (e: Throwable) {
            diagnostics.log("browser upload failed: ${e.javaClass.simpleName}: ${e.message}")
            throw ApiException(ErrorCode.INTERNAL_ERROR)
        } finally {
            if (!committed) {
                val open = pending
                if (open != null) {
                    withContext(NonCancellable) {
                        runCatching { open.abort() }
                            .onFailure { diagnostics.log("browser upload cleanup failed: ${it.javaClass.simpleName}") }
                    }
                }
            }
            handle.pending = null
            synchronized(browserUploadsLock) { browserUploads -= handle }
        }
    }

    private suspend fun abortBrowserUploads() {
        val snapshot = synchronized(browserUploadsLock) { browserUploads.toList() }
        for (handle in snapshot) {
            handle.aborted = true
            val pending = handle.pending
            if (pending != null) {
                withContext(NonCancellable) {
                    runCatching { pending.abort() }
                        .onFailure { diagnostics.log("browser upload abort failed: ${it.javaClass.simpleName}") }
                }
            }
        }
    }

    /**
     * Cancels an in-flight transfer started by this app. Downloads abort the HTTP stream and delete
     * their pending payload; uploads close the source stream and abort the response.
     */
    fun cancelTransfer(transferId: String): Boolean {
        val handle = synchronized(handlesLock) { handles[transferId] } ?: return false
        handle.cancelledByCaller = true
        runCatching { handle.abortAction?.invoke() }
        handle.job?.cancel(CancellationException("cancelled by user"))
        return true
    }

    /** Removes terminal transfer cards. In-flight transfers keep reporting progress. */
    fun clearFinishedTransfers() = board.clearFinished()

    private fun failureFor(e: Throwable): Pair<ErrorCode, String> = when (e) {
        is ApiException -> e.errorCode to e.userMessage
        is DestinationUnavailableException -> ErrorCode.DESTINATION_UNAVAILABLE to UserMessages.DESTINATION_UNAVAILABLE
        is TimeoutCancellationException -> ErrorCode.INTERNAL_ERROR to UserMessages.CONNECT_FAILED
        is IOException -> ErrorCode.INTERNAL_ERROR to UserMessages.CONNECTION_INTERRUPTED
        else -> ErrorCode.INTERNAL_ERROR to UserMessages.TRANSFER_FAILED
    }

    // ---------------------------------------------------------------------------------------------
    // Serving published content (Android is the sender)
    // ---------------------------------------------------------------------------------------------

    /**
     * Validates a content request: online, registered file, free device pair, readable source.
     * The source is opened only here, when a real HTTP request arrives.
     */
    internal suspend fun prepareUpload(
        fileId: String,
        remoteHostAddress: String,
        publicOnly: Boolean = false,
        inviteToken: String? = null
    ): PreparedUpload {
        if (!isOnline()) {
            val state = _status.value.state
            throw if (state == ServiceState.OFFLINE) ApiException(ErrorCode.DEVICE_OFFLINE) else
                ApiException(ErrorCode.SERVICE_UNAVAILABLE)
        }
        var encryptToken: String? = null
        val source = if (publicOnly) {
            // Public channel: published public files and browser uploads, plaintext, no invitation.
            val published = synchronized(publishedLock) {
                val entry = sources[fileId]
                if (entry != null && entry.visibility == FileVisibility.PUBLIC) entry.source else null
            }
            val found = published ?: synchronized(publicUploadLock) { publicUploadSources[fileId] }
            found ?: throw ApiException(ErrorCode.FILE_NOT_FOUND)
        } else if (inviteToken != null) {
            // Invitation download: token must exist for this file, target the requesting address and
            // not be expired. Payload is encrypted with the token-derived AES-CTR stream.
            val valid = synchronized(inviteLock) {
                val now = clock()
                pruneInvitesLocked(now)
                val invite = invites[inviteToken]
                invite != null && invite.fileId == fileId &&
                    invite.targetAddress == remoteHostAddress && invite.expiresAtEpochMillis >= now
            }
            if (!valid) throw ApiException(ErrorCode.INVITE_INVALID)
            val published = synchronized(publishedLock) { sources[fileId]?.source }
                ?: throw ApiException(ErrorCode.FILE_NOT_FOUND)
            encryptToken = inviteToken
            published
        } else {
            // Non-public endpoint without an invitation: only public files may be fetched (for
            // device-detail downloads); private files require an invitation token.
            val entry = synchronized(publishedLock) { sources[fileId] }
                ?: throw ApiException(ErrorCode.FILE_NOT_FOUND)
            if (entry.visibility != FileVisibility.PUBLIC) throw ApiException(ErrorCode.INVITE_INVALID)
            entry.source
        }
        val transferId = randomId()
        if (!acquirePair(remoteHostAddress, transferId)) {
            throw ApiException(ErrorCode.TRANSFER_IN_PROGRESS, "对方正在传输其他文件，请稍后再试")
        }
        val stream: ContentStream = try {
            val opened = source.open()
            val tokenForEncryption = encryptToken
            if (tokenForEncryption != null) InviteCrypto.encryptingStream(opened, tokenForEncryption, fileId) else opened
        } catch (e: CancellationException) {
            releasePair(remoteHostAddress, transferId)
            throw e
        } catch (e: ContentUnavailableException) {
            releasePair(remoteHostAddress, transferId)
            throw ApiException(ErrorCode.SOURCE_UNREADABLE, UserMessages.SOURCE_UNAVAILABLE, cause = e)
        } catch (e: Exception) {
            releasePair(remoteHostAddress, transferId)
            throw ApiException(ErrorCode.SOURCE_UNREADABLE, UserMessages.SOURCE_UNAVAILABLE, cause = e)
        }
        val device = discovery.devices.value.firstOrNull { it.hostAddress == remoteHostAddress }
        val name = FileNamePolicy.sanitize(source.name)
        val length = stream.lengthBytes?.takeIf { it >= 0 }
        val control = board.begin(
            transferId = transferId,
            direction = TransferDirection.SEND,
            fileName = name,
            peerDeviceId = device?.deviceId,
            peerDeviceName = device?.deviceName ?: "局域网设备",
            totalBytes = length ?: source.sizeBytes?.takeIf { it >= 0 }
        )
        val handle = ActiveHandle(transferId, control, remoteHostAddress, TransferDirection.SEND)
        handle.job = currentCoroutineContext()[Job]
        handle.abortAction = { runCatching { stream.close() } }
        registerHandle(handle)
        return PreparedUpload(handle, stream, length, name)
    }

    /**
     * Saves a browser-uploaded public file into the normal receive directory as a downloadable
     * copy. The public-only source remains available on the public channel.
     */
    suspend fun downloadPublicUploadToReceive(fileId: String): TransferOutcome {
        if (!isOnline()) {
            return TransferOutcome.Failed(null, ErrorCode.DEVICE_OFFLINE, UserMessages.SELF_OFFLINE)
        }
        val source = synchronized(publicUploadLock) { publicUploadSources[fileId] }
            ?: return TransferOutcome.Failed(null, ErrorCode.FILE_NOT_FOUND, "文件不存在或已失效")
        val pending = try {
            receiveStore.createPending(source.name)
        } catch (e: Exception) {
            return TransferOutcome.Failed(null, ErrorCode.DESTINATION_UNAVAILABLE, UserMessages.DESTINATION_UNAVAILABLE)
        }
        var committed = false
        try {
            val buffer = ByteArray(config.transferBufferBytes)
            var total = 0L
            withContext(Dispatchers.IO) {
                val stream = source.open()
                try {
                    val input = stream.input
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        pending.write(buffer, 0, read)
                        total += read
                    }
                } finally {
                    runCatching { stream.close() }
                }
            }
            val savedName = pending.commit()
            committed = true
            return TransferOutcome.Completed(randomId(), savedName, total)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ContentUnavailableException) {
            return TransferOutcome.Failed(null, ErrorCode.SOURCE_UNREADABLE, UserMessages.SOURCE_UNAVAILABLE)
        } catch (e: DestinationUnavailableException) {
            return TransferOutcome.Failed(null, ErrorCode.DESTINATION_UNAVAILABLE, UserMessages.DESTINATION_UNAVAILABLE)
        } catch (e: Exception) {
            return TransferOutcome.Failed(null, ErrorCode.INTERNAL_ERROR, UserMessages.TRANSFER_FAILED)
        } finally {
            if (!committed) {
                withContext(NonCancellable) {
                    runCatching { pending.abort() }
                }
            }
        }
    }

    /**
     * Streams the opened source into [write] using one reusable buffer. Throws on source read or
     * response write failure so the HTTP server aborts the response (the receiver detects the
     * incomplete body and discards its pending payload).
     */
    internal suspend fun pumpUpload(upload: PreparedUpload, write: suspend (ByteArray, Int, Int) -> Unit) {
        val handle = upload.handle
        val control = handle.control
        var terminalRecorded = false
        try {
            val buffer = ByteArray(config.transferBufferBytes)
            board.markTransferring(control)
            withContext(Dispatchers.IO) {
                val input = upload.stream.input
                val expected = upload.contentLength
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (handle.cancelledByCaller) throw CancellationException("transfer cancelled")
                    val wanted = if (expected != null) {
                        val remaining = expected - total
                        if (remaining <= 0) break
                        remaining.coerceAtMost(buffer.size.toLong()).toInt()
                    } else {
                        buffer.size
                    }
                    val read = input.read(buffer, 0, wanted)
                    if (read < 0) {
                        if (expected != null && total < expected) {
                            throw IOException("source ended after $total of $expected bytes")
                        }
                        break
                    }
                    if (read == 0) continue
                    write(buffer, 0, read)
                    total += read
                    control.addBytes(read)
                }
            }
            board.complete(control)
            terminalRecorded = true
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                board.cancel(control, UserMessages.TRANSFER_CANCELLED)
                terminalRecorded = true
            }
            throw e
        } catch (e: Throwable) {
            diagnostics.log("upload failed: ${e.javaClass.simpleName}: ${e.message}")
            withContext(NonCancellable) {
                if (handle.cancelledByCaller) {
                    board.cancel(control, UserMessages.TRANSFER_CANCELLED)
                } else {
                    board.fail(control, ErrorCode.INTERNAL_ERROR, UserMessages.UPLOAD_INTERRUPTED)
                }
                terminalRecorded = true
            }
            throw e
        } finally {
            withContext(NonCancellable) {
                if (!terminalRecorded) board.cancel(control, UserMessages.TRANSFER_CANCELLED)
                runCatching { upload.stream.close() }
                releasePair(handle.pairHost, handle.transferId)
                unregisterHandle(handle)
            }
        }
    }

    /** Exposed to the HTTP layer for GET /api/v1/device. */
    internal fun deviceInfoDto(): DeviceInfoDto = DeviceInfoDto(
        protocolVersion = Protocol.VERSION,
        deviceId = localDevice.deviceId,
        deviceName = localDevice.deviceName,
        platform = localDevice.platform.wire,
        appVersion = localDevice.appVersion
    )

    // ---------------------------------------------------------------------------------------------
    // Internal bookkeeping
    // ---------------------------------------------------------------------------------------------

    private fun acquirePair(hostAddress: String, transferId: String): Boolean = synchronized(pairsLock) {
        if (activePairs.containsKey(hostAddress)) return false
        activePairs[hostAddress] = transferId
        true
    }

    private fun releasePair(hostAddress: String, transferId: String) {
        synchronized(pairsLock) {
            if (activePairs[hostAddress] == transferId) activePairs.remove(hostAddress)
        }
    }

    private fun registerHandle(handle: ActiveHandle) {
        synchronized(handlesLock) { handles[handle.transferId] = handle }
    }

    private fun unregisterHandle(handle: ActiveHandle) {
        synchronized(handlesLock) { handles.remove(handle.transferId) }
    }

    private fun cancelAllHandles() {
        val snapshot = synchronized(handlesLock) { handles.values.toList() }
        for (handle in snapshot) {
            handle.cancelledByCaller = true
            runCatching { handle.abortAction?.invoke() }
            handle.job?.cancel(CancellationException("service stopped"))
        }
    }

    private suspend fun waitForNoActiveHandles(timeoutMillis: Long) {
        withTimeoutOrNull(timeoutMillis) {
            while (synchronized(handlesLock) { handles.isNotEmpty() }) delay(15)
        }
    }

    private fun sweepOffers() {
        val now = clock()
        val devices = try {
            discovery.devices.value.associateBy { it.deviceId }
        } catch (_: Exception) {
            emptyMap()
        }
        val expiredIncoming = ArrayList<IncomingOffer>()
        val expiredOutgoing = ArrayList<OutgoingOffer>()
        synchronized(offerLock) {
            val iterator = pendingOffers.entries.iterator()
            while (iterator.hasNext()) {
                val offer = iterator.next().value
                val device = devices[offer.sourceDeviceId]
                val sourceGone = device == null || device.httpPort != offer.sourceHttpPort
                if (offer.expiresAtEpochMillis <= now || sourceGone) {
                    iterator.remove()
                    putOfferHistoryLocked(offer.offerId, IncomingOfferState.EXPIRED)
                    expiredIncoming += offer
                }
            }
            if (expiredIncoming.isNotEmpty()) _incomingOffers.value = pendingOffers.values.toList()

            var outgoingChanged = false
            val updated = _outgoingOffers.value.map { offer ->
                val active = offer.status == OutgoingOfferStatus.SENDING || offer.status == OutgoingOfferStatus.WAITING_FOR_RECEIVER
                val target = devices[offer.targetDeviceId]
                val targetGone = target == null || target.httpPort != offer.targetHttpPort
                if (active && (offer.expiresAtEpochMillis <= now || targetGone)) {
                    outgoingChanged = true
                    val copy = offer.copy(
                        status = OutgoingOfferStatus.EXPIRED,
                        message = if (offer.expiresAtEpochMillis <= now) UserMessages.OFFER_EXPIRED else "对方已离线，邀请已失效"
                    )
                    expiredOutgoing += offer
                    copy
                } else offer
            }
            if (outgoingChanged) _outgoingOffers.value = updated
        }
        for (offer in expiredIncoming) _events.tryEmit(BackendEvent.IncomingOfferExpired(offer.offerId, offer.fileName))
        for (offer in expiredOutgoing) _events.tryEmit(BackendEvent.OutgoingOfferExpired(offer.offerId, offer.fileName))
    }

    private fun expireOffersForShutdown(): List<IncomingOffer> {
        val expired = ArrayList<IncomingOffer>()
        synchronized(offerLock) {
            for ((id, offer) in pendingOffers) {
                putOfferHistoryLocked(id, IncomingOfferState.EXPIRED)
                expired += offer
            }
            pendingOffers.clear()
            if (expired.isNotEmpty()) _incomingOffers.value = emptyList()
            val updatedOutgoing = _outgoingOffers.value.map { offer ->
                if (offer.status == OutgoingOfferStatus.SENDING || offer.status == OutgoingOfferStatus.WAITING_FOR_RECEIVER) {
                    offer.copy(status = OutgoingOfferStatus.EXPIRED, message = "当前已离线，邀请已失效")
                } else offer
            }
            _outgoingOffers.value = updatedOutgoing
        }
        return expired
    }

    private fun putOfferHistoryLocked(offerId: String, state: IncomingOfferState) {
        offerHistory.remove(offerId)
        offerHistory[offerId] = state
        if (offerHistory.size > Protocol.OFFER_HISTORY_LIMIT) {
            val excess = offerHistory.size - Protocol.OFFER_HISTORY_LIMIT
            val removable = offerHistory.keys.filter { !pendingOffers.containsKey(it) }.take(excess)
            for (key in removable) offerHistory.remove(key)
        }
    }

    private fun addOutgoing(offer: OutgoingOffer) {
        synchronized(offerLock) {
            val list = _outgoingOffers.value.toMutableList()
            list += offer
            while (list.size > config.maxOutgoingOffers) {
                val index = list.indexOfFirst {
                    it.status == OutgoingOfferStatus.EXPIRED || it.status == OutgoingOfferStatus.FAILED
                }
                if (index < 0) break
                list.removeAt(index)
            }
            _outgoingOffers.value = list
        }
    }

    private fun updateOutgoing(offerId: String, status: OutgoingOfferStatus, message: String?) {
        synchronized(offerLock) {
            val entry = _outgoingOffers.value.firstOrNull { it.offerId == offerId } ?: return
            if (entry.status != OutgoingOfferStatus.SENDING) return
            replaceOutgoingLocked(offerId, entry.copy(status = status, message = message))
        }
    }

    private fun replaceOutgoingLocked(offerId: String, replacement: OutgoingOffer) {
        _outgoingOffers.value = _outgoingOffers.value.map { if (it.offerId == offerId) replacement else it }
    }

    private fun isValidIdentifier(value: String): Boolean =
        value.isNotBlank() && value.length <= Protocol.MAX_ID_LENGTH &&
            value.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }
}
