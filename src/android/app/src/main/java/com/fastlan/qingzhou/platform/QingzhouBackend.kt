package com.fastlan.qingzhou.platform

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.fastlan.qingzhou.backend.model.BackendEvent
import com.fastlan.qingzhou.backend.model.BackendStatus
import com.fastlan.qingzhou.backend.model.DevicePlatform
import com.fastlan.qingzhou.backend.model.DiagnosticSink
import com.fastlan.qingzhou.backend.model.DiscoveredDevice
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.IncomingDownloadRequest
import com.fastlan.qingzhou.backend.model.IncomingOffer
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.model.OfferSendOutcome
import com.fastlan.qingzhou.backend.model.OutgoingOffer
import com.fastlan.qingzhou.backend.model.RemoteFileInfo
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.model.TransferSnapshot
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.session.BackendConfig
import com.fastlan.qingzhou.backend.session.QingzhouEngine
import com.fastlan.qingzhou.backend.session.RemoteFilesOutcome
import com.fastlan.qingzhou.backend.transfer.FileNamePolicy
import com.fastlan.qingzhou.model.NearbyDevice
import com.fastlan.qingzhou.model.Platform
import com.fastlan.qingzhou.model.PublishedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

sealed interface PublishResult {
    data class Success(val file: PublishedFile) : PublishResult
    data class Failure(val message: String) : PublishResult
}

/**
 * Android-facing entry point over the pure JVM backend engine.
 *
 * Wiring summary for the UI layer:
 * - create via [getInstance] (per-process deviceId, no persistence);
 * - [QingzhouShareService] owns the online lifecycle: it starts [startForeground] after
 *   ACCESS_LOCAL_NETWORK is granted and stops via [stopToBackground] only when sharing ends, so
 *   the LAN HTTP server stays reachable while the app is in the background;
 * - [restartForNetworkChange] rebinds presence + HTTP after a Wi-Fi / hotspot change;
 * - collect [nearbyDevices], [publishedFiles], [incomingOffers], [transfers], [status], [events];
 * - browse/download with [listRemoteFiles] / [downloadRemoteFile]; send offers with [sendOffer];
 *   answer offers with [acceptOffer] / [rejectOffer]; cancel with [cancelTransfer].
 *
 * All state is in memory. Nothing is written to Preferences/DataStore/files/logs; the only disk
 * writes are the final received files (and their single pending MediaStore payload while running).
 */
class QingzhouBackend(
    context: Context,
    config: BackendConfig = BackendConfig()
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val localDevice: LocalDevice = LocalDevice(
        deviceId = UUID.randomUUID().toString(),
        deviceName = resolveDeviceName(appContext),
        platform = DevicePlatform.ANDROID,
        appVersion = Protocol.APP_VERSION
    )

    private val receiveStore = AndroidMediaStoreReceiveStore(appContext.contentResolver)

    init {
        // Upgrade migration: the old version stored browser-uploaded files in this directory.
        // New versions relay browser online sources and never create it; remove any leftovers.
        runCatching { File(appContext.filesDir, "public-uploads").deleteRecursively() }
    }

    // Some Wi-Fi drivers filter broadcast frames unless a multicast lock is held. Normal permission,
    // acquired only while the app is online in the foreground and released on background.
    private val discoveryMulticastLock: WifiManager.MulticastLock? = runCatching {
        (appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("lanxfer-discovery")
            ?.apply { setReferenceCounted(false) }
    }.getOrNull()
    // Diagnostics go to logcat only (never to files), mirroring the protocol's debug-console rule.
    private val diagnostics = DiagnosticSink { message ->
        runCatching { Log.d("Qingzhou", message) }
    }

    private val engine = QingzhouEngine(
        localDevice = localDevice,
        receiveStore = receiveStore,
        config = config,
        diagnostics = diagnostics
    )

    private val uriByFileId = MutableStateFlow<Map<String, Uri>>(emptyMap())
    private val _downloadHistory = MutableStateFlow<List<CompletedDownload>>(emptyList())
    val downloadHistory: StateFlow<List<CompletedDownload>> = _downloadHistory.asStateFlow()

    fun refreshDownloadHistory() {
        _downloadHistory.value = receiveStore.listCompletedDownloads()
    }

    val status: StateFlow<BackendStatus> = engine.status

    /** Raw discovered devices including host address; UI normally uses [nearbyDevices]. */
    val discoveredDevices: StateFlow<List<DiscoveredDevice>> = engine.nearbyDevices

    val incomingOffers: StateFlow<List<IncomingOffer>> = engine.incomingOffers
    val incomingDownloadRequests: StateFlow<List<IncomingDownloadRequest>> = engine.incomingDownloadRequests
    val outgoingOffers: StateFlow<List<OutgoingOffer>> = engine.outgoingOffers
    val transfers: StateFlow<List<TransferSnapshot>> = engine.transfers
    val events: SharedFlow<BackendEvent> = engine.events

    /** Published files in the UI model, including the in-memory source URI. */
    val publishedFiles: StateFlow<List<PublishedFile>> =
        combine(engine.publishedFiles, uriByFileId) { files, uris ->
            files.map { info ->
                PublishedFile(
                    id = info.fileId,
                    name = info.name,
                    sizeBytes = info.sizeBytes,
                    // Browser uploads have no SAF URI; they are exposed from their committed
                    // MediaStore item inside the engine, so Uri.EMPTY is fine for display/removal.
                    sourceUri = uris[info.fileId] ?: Uri.EMPTY,
                    visibility = info.visibility
                )
            }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Browser online-source files shown only on the public channel (never in 已发布). */
    val relayFiles: StateFlow<List<RemoteFileInfo>> =
        engine.relayFiles.map { list ->
            list.map { RemoteFileInfo(it.fileId, it.name, it.sizeBytes, it.modifiedAtEpochMillis) }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Online peers in the UI model. */
    val nearbyDevices: StateFlow<List<NearbyDevice>> =
        engine.nearbyDevices.map { devices ->
            devices.map { device ->
                NearbyDevice(
                    id = device.deviceId,
                    name = device.deviceName,
                    platform = when (device.platform) {
                        DevicePlatform.WINDOWS -> Platform.WINDOWS
                        DevicePlatform.ANDROID -> Platform.ANDROID
                    },
                    httpPort = device.httpPort,
                    lastSeenEpochMillis = device.lastSeenEpochMillis
                )
            }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /**
     * Enters the online foreground state: cleans orphaned pending downloads once per process,
     * starts the LAN HTTP server on an OS-assigned port and begins UDP presence broadcasts.
     * Call only when ACCESS_LOCAL_NETWORK (API 37+) is granted and an Activity is visible.
     */
    suspend fun startForeground() {
        if (!hasLocalNetworkPermission()) return
        val state = engine.status.value.state
        if (state == ServiceState.ONLINE || state == ServiceState.STARTING) return
        runCatching { discoveryMulticastLock?.acquire() }
            .onFailure { diagnostics.log("multicast lock acquire failed: ${it.javaClass.simpleName}") }
        diagnostics.log("multicast lock held=${discoveryMulticastLock?.isHeld == true}")
        try {
            engine.startForeground()
        } finally {
            if (engine.status.value.state != ServiceState.ONLINE) {
                runCatching { if (discoveryMulticastLock?.isHeld == true) discoveryMulticastLock.release() }
            }
        }
        val status = engine.status.value
        diagnostics.log("foreground start result: state=${status.state} port=${status.httpPort} message=${status.message}")
    }

    /**
     * Stops sharing: broadcasts and HTTP stop immediately, active transfers are cancelled with
     * their pending MediaStore item removed, and pending offers expire. Called by the share
     * foreground service when the user stops sharing or the service is destroyed.
     */
    suspend fun stopToBackground() {
        try {
            engine.stopToBackground()
        } finally {
            runCatching { if (discoveryMulticastLock?.isHeld == true) discoveryMulticastLock.release() }
        }
    }

    /** Rebinds HTTP/discovery after a network change (Wi-Fi switch, hotspot toggling). */
    suspend fun restartForNetworkChange() {
        stopToBackground()
        startForeground()
    }

    /** Android 17+ requires ACCESS_LOCAL_NETWORK for UDP broadcast and TCP sockets. */
    fun hasLocalNetworkPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 37) return true
        return ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** Releases the HTTP client and background loops. Only call when the process is ending. */
    suspend fun shutdown() {
        engine.shutdown()
        scope.cancel()
    }

    /**
     * Registers a SAF document URI for this session. Reads metadata only; never copies, moves or
     * modifies the file and never calls takePersistableUriPermission. The source is opened only
     * when a peer requests its content.
     */
    suspend fun publish(uri: Uri, visibility: FileVisibility = FileVisibility.PRIVATE): PublishResult = withContext(Dispatchers.IO) {
        try {
            val metadata = AndroidFileMetadataReader.read(appContext.contentResolver, uri)
            val fileId = UUID.randomUUID().toString()
            val source = AndroidUriContentSource(
                fileId = fileId,
                name = metadata.displayName,
                contentResolver = appContext.contentResolver,
                uri = uri,
                sizeBytes = metadata.sizeBytes,
                modifiedAtEpochMillis = metadata.modifiedAtEpochMillis
            )
            val info = engine.publish(source)
            if (visibility != info.visibility) engine.setVisibility(info.fileId, visibility)
            uriByFileId.update { it + (info.fileId to uri) }
            PublishResult.Success(
                PublishedFile(id = info.fileId, name = info.name, sizeBytes = info.sizeBytes, sourceUri = uri, visibility = visibility)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PublishResult.Failure("无法读取所选文件，请重新选择")
        }
    }

    /** Removes only the in-memory registration; the source document is untouched. */
    fun unpublish(fileId: String): Boolean {
        val removed = engine.unpublish(fileId)
        if (removed) uriByFileId.update { it - fileId }
        return removed
    }

    /** Switches a local file between private and public-channel visibility (memory only). */
    fun setPublishedVisibility(fileId: String, visibility: FileVisibility): Boolean =
        engine.setVisibility(fileId, visibility)

    /** Browser URL of this device's public channel while online, otherwise null. */
    fun browserUrl(): String? = engine.browserUrl()

    /** Lists files currently published by an online peer (device detail view). */
    suspend fun listRemoteFiles(deviceId: String): RemoteFilesOutcome = engine.listRemoteFiles(deviceId)

    /** Lists only the files an online peer exposes on its public channel. */
    suspend fun listRemotePublicFiles(deviceId: String): RemoteFilesOutcome = engine.listRemotePublicFiles(deviceId)

    /** Downloads one file from a peer's published list. Suspends until finished/cancelled/failed. */
    suspend fun downloadRemoteFile(deviceId: String, file: RemoteFileInfo): TransferOutcome =
        engine.downloadRemoteFile(deviceId, file.fileId, file.name, file.sizeBytes)

    /** Downloads a file shown in the public channel through the public content endpoint. */
    suspend fun downloadPublicRemoteFile(deviceId: String, file: RemoteFileInfo): TransferOutcome =
        engine.downloadRemoteFile(deviceId, file.fileId, file.name, file.sizeBytes, publicContent = true)

    /** Requests approval from the source device, then downloads its private file with the issued token. */
    suspend fun downloadPrivateRemoteFile(
        deviceId: String,
        file: RemoteFileInfo,
        onWaiting: () -> Unit
    ): TransferOutcome = engine.downloadRemoteFileWithRequest(
        deviceId, file.fileId, file.name, file.sizeBytes, onWaiting
    )

    /** Source device user approves a received download request for a private file. */
    fun approveDownloadRequest(requestId: String): Boolean = engine.approveDownloadRequest(requestId)

    /** Source device user rejects a received download request. */
    fun rejectDownloadRequest(requestId: String): Boolean = engine.rejectDownloadRequest(requestId)

    /** Saves a local browser online-source file into Download/轻舟 as the user's own copy. */
    suspend fun downloadLocalRelayFile(fileId: String): TransferOutcome =
        engine.downloadRelayFileToReceive(fileId)

    /** Sends a receive invitation for a locally published file to one online device. */
    suspend fun sendOffer(deviceId: String, fileId: String): OfferSendOutcome =
        engine.sendOffer(deviceId, fileId)

    /** User pressed "接收": starts downloading from the offer's sender. */
    suspend fun acceptOffer(offerId: String): TransferOutcome = engine.acceptOffer(offerId)

    /** User pressed "拒绝": no content request is made. */
    fun rejectOffer(offerId: String): Boolean = engine.rejectOffer(offerId)

    fun cancelTransfer(transferId: String): Boolean = engine.cancelTransfer(transferId)

    fun clearFinishedTransfers() = engine.clearFinishedTransfers()

    private fun resolveDeviceName(context: Context): String {
        val systemName = runCatching {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        }.getOrNull()
        val candidate = systemName?.trim()?.takeIf { it.isNotEmpty() }
            ?: Build.MODEL?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Android 设备"
        return FileNamePolicy.sanitize(candidate).take(Protocol.MAX_DEVICE_NAME_LENGTH)
    }

    companion object {
        @Volatile
        private var instance: QingzhouBackend? = null

        /** One backend per app process, giving each app launch its own random deviceId. */
        fun getInstance(context: Context): QingzhouBackend =
            instance ?: synchronized(this) {
                instance ?: QingzhouBackend(context.applicationContext).also { instance = it }
            }
    }
}
