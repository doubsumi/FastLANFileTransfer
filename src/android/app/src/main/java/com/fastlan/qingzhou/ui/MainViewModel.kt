package com.fastlan.qingzhou.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.fastlan.qingzhou.backend.model.BackendEvent
import com.fastlan.qingzhou.backend.model.BackendStatus
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.IncomingDownloadRequest
import com.fastlan.qingzhou.backend.model.IncomingOffer
import com.fastlan.qingzhou.backend.model.OfferSendOutcome
import com.fastlan.qingzhou.backend.model.OutgoingOffer
import com.fastlan.qingzhou.backend.model.RemoteFileInfo
import com.fastlan.qingzhou.backend.model.TransferDirection
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.model.TransferPhase
import com.fastlan.qingzhou.backend.model.TransferSnapshot
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.session.RemoteFilesOutcome
import com.fastlan.qingzhou.model.NearbyDevice
import com.fastlan.qingzhou.model.Platform
import com.fastlan.qingzhou.model.PublishedFile
import com.fastlan.qingzhou.platform.CompletedDownload
import com.fastlan.qingzhou.platform.QingzhouBackend
import com.fastlan.qingzhou.platform.PublishResult
import com.fastlan.qingzhou.platform.QingzhouShareService
import com.fastlan.qingzhou.ui.settings.SettingsStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** State of the file list shown for one remote device. */
data class RemoteBrowserState(
    val device: NearbyDevice,
    val loading: Boolean,
    val files: List<RemoteFileInfo> = emptyList(),
    val error: String? = null
)

/** One aggregated entry in the public channel: a local public file or a peer's public file. */
data class PublicChannelItem(
    val deviceId: String,
    val deviceName: String,
    val platform: Platform,
    val file: RemoteFileInfo,
    val isLocal: Boolean,
    val isBrowserRelay: Boolean = false
)

/** A device conversation recorded in memory after any interaction (including offers). */
data class ConversationEntry(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    val httpPort: Int,
    val lastInteractionEpochMillis: Long,
    val lastPreview: String
)

/**
 * Holds the screen state that outlives configuration changes and translates backend results into
 * short, user-facing snackbar messages. All transfer facts still live in the in-memory backend.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val backend = QingzhouBackend.getInstance(application)
    val settingsStore = SettingsStore(application)

    val deviceName: String = backend.localDevice.deviceName
    val status: StateFlow<BackendStatus> = backend.status
    val nearbyDevices: StateFlow<List<NearbyDevice>> = backend.nearbyDevices
    val publishedFiles: StateFlow<List<PublishedFile>> = backend.publishedFiles
    val incomingOffers: StateFlow<List<IncomingOffer>> = backend.incomingOffers
    val incomingDownloadRequests: StateFlow<List<IncomingDownloadRequest>> = backend.incomingDownloadRequests
    val transfers: StateFlow<List<TransferSnapshot>> = backend.transfers
    val outgoingOffers: StateFlow<List<OutgoingOffer>> = backend.outgoingOffers
    val downloadHistory: StateFlow<List<CompletedDownload>> = backend.downloadHistory

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 24)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _remoteBrowser = MutableStateFlow<RemoteBrowserState?>(null)
    val remoteBrowser: StateFlow<RemoteBrowserState?> = _remoteBrowser.asStateFlow()

    private val conversationsById = MutableStateFlow<Map<String, ConversationEntry>>(emptyMap())
    val conversations: StateFlow<List<ConversationEntry>> = combine(
        conversationsById, nearbyDevices
    ) { entries, devices ->
        val online = devices.associateBy { it.id }
        entries.values
            .sortedByDescending { it.lastInteractionEpochMillis }
            .map { entry ->
                val device = online[entry.deviceId]
                if (device != null) entry.copy(name = device.name, platform = device.platform, httpPort = device.httpPort)
                else entry
            }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Latest public files per online peer deviceId; pruned automatically when devices leave. */
    private val remotePublicFiles = MutableStateFlow<Map<String, List<RemoteFileInfo>>>(emptyMap())

    /**
     * Public channel aggregated in memory: local public files plus nearby online peers' public
     * files. No center node; a device leaving the discovery list removes its entries immediately.
     */
    val publicChannel: StateFlow<List<PublicChannelItem>> = combine(
        backend.publishedFiles,
        backend.relayFiles,
        backend.nearbyDevices,
        remotePublicFiles
    ) { localFiles, relayFiles, devices, remote ->
        val items = ArrayList<PublicChannelItem>()
        localFiles.filter { it.visibility == FileVisibility.PUBLIC }.forEach { file ->
            items += PublicChannelItem(
                deviceId = backend.localDevice.deviceId,
                deviceName = backend.localDevice.deviceName,
                platform = Platform.ANDROID,
                file = RemoteFileInfo(file.id, file.name, file.sizeBytes),
                isLocal = true
            )
        }
        relayFiles.forEach { file ->
            items += PublicChannelItem(
                deviceId = backend.localDevice.deviceId,
                deviceName = backend.localDevice.deviceName,
                platform = Platform.ANDROID,
                file = file,
                isLocal = true,
                isBrowserRelay = true
            )
        }
        devices.forEach { device ->
            remote[device.id].orEmpty().forEach { file ->
                items += PublicChannelItem(device.id, device.name, device.platform, file, isLocal = false)
            }
        }
        items.sortedWith(
            compareBy(
                { !it.isLocal },
                { it.isBrowserRelay },
                { it.deviceName.lowercase() },
                { it.file.name.lowercase() }
            )
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val reportedTerminalTransfers = HashSet<String>()
    private val pendingPrivateRequests = HashSet<String>()

    init {
        backend.refreshDownloadHistory()
        viewModelScope.launch {
            backend.events.collect { event ->
                when (event) {
                    is BackendEvent.IncomingOfferExpired -> emitMessage("「${event.fileName}」的接收邀请已过期")
                    is BackendEvent.OutgoingOfferExpired -> emitMessage("发给对方的「${event.fileName}」接收通知已失效")
                }
            }
        }
        // Any incoming offer adds the sender to the conversation list, even when rejected.
        viewModelScope.launch {
            incomingOffers.collect { offers ->
                for (offer in offers) {
                    recordConversation(
                        deviceId = offer.sourceDeviceId,
                        name = offer.sourceDeviceName,
                        platform = nearbyDevices.value.firstOrNull { it.id == offer.sourceDeviceId }?.platform ?: Platform.WINDOWS,
                        httpPort = offer.sourceHttpPort,
                        preview = "发来「${offer.fileName}」"
                    )
                }
            }
        }
        // Poll nearby peers' public channel lists (small JSON, in memory, no persistence).
        viewModelScope.launch {
            while (isActive) {
                val online = backend.status.value.state == com.fastlan.qingzhou.backend.model.ServiceState.ONLINE
                val devices = backend.nearbyDevices.value
                if (online && devices.isNotEmpty()) {
                    val results = devices.map { device ->
                        async { device.id to backend.listRemotePublicFiles(device.id) }
                    }.awaitAll()
                    val updated = LinkedHashMap<String, List<RemoteFileInfo>>()
                    for ((deviceId, outcome) in results) {
                        if (outcome is RemoteFilesOutcome.Success) updated[deviceId] = outcome.files
                    }
                    remotePublicFiles.value = updated
                } else if (remotePublicFiles.value.isNotEmpty()) {
                    remotePublicFiles.value = emptyMap()
                }
                delay(2500)
            }
        }
        viewModelScope.launch {
            backend.transfers.collect { list ->
                for (snapshot in list) {
                    val peerId = snapshot.peerDeviceId
                    if (peerId != null && snapshot.peerDeviceName.isNotBlank()) {
                        recordConversation(
                            deviceId = peerId,
                            name = snapshot.peerDeviceName,
                            platform = nearbyDevices.value.firstOrNull { it.id == peerId }?.platform ?: Platform.WINDOWS,
                            httpPort = 45871,
                            preview = "「${snapshot.fileName}」${if (snapshot.direction == TransferDirection.RECEIVE) "已接收" else "已发送"}"
                        )
                    }
                    if (snapshot.isActive) continue
                    if (!reportedTerminalTransfers.add(snapshot.transferId)) continue
                    if (snapshot.phase == TransferPhase.COMPLETED && snapshot.direction == TransferDirection.RECEIVE) {
                        backend.refreshDownloadHistory()
                    }
                    val message = when (snapshot.phase) {
                        TransferPhase.COMPLETED -> {
                            if (snapshot.direction == TransferDirection.RECEIVE) {
                                "已保存「${snapshot.savedFileName ?: snapshot.fileName}」到 下载/轻舟"
                            } else {
                                "「${snapshot.fileName}」已发送，对方已保存"
                            }
                        }
                        TransferPhase.CANCELLED -> "已取消「${snapshot.fileName}」的传输"
                        TransferPhase.FAILED -> snapshot.userMessage ?: "「${snapshot.fileName}」传输失败"
                        else -> null
                    }
                    if (message != null) emitMessage(message)
                }
                if (reportedTerminalTransfers.size > 128) {
                    val stillPresent = list.mapTo(HashSet()) { it.transferId }
                    reportedTerminalTransfers.retainAll(stillPresent)
                }
            }
        }
    }

    private fun recordConversation(
        deviceId: String,
        name: String,
        platform: Platform,
        httpPort: Int,
        preview: String
    ) {
        if (deviceId == backend.localDevice.deviceId || deviceId.isBlank()) return
        conversationsById.update { current ->
            val existing = current[deviceId]
            val now = System.currentTimeMillis()
            val shouldAdvance = existing == null || now - existing.lastInteractionEpochMillis > 1500 ||
                existing.lastPreview != preview
            if (!shouldAdvance) current
            else current + (deviceId to ConversationEntry(deviceId, name, platform, httpPort, now, preview))
        }
    }

    /** User taps "开启共享"/"重试": clears the manual-stop flag and starts the foreground service. */
    fun retryStart() {
        QingzhouShareService.startManually(getApplication())
    }

    /** User taps "停止共享": stops the foreground service and keeps it off until manually started. */
    fun stopSharing() {
        QingzhouShareService.stop(getApplication())
    }

    /** Registers one or more SAF documents; each is published independently. */
    fun publish(uris: List<Uri>, visibility: FileVisibility = FileVisibility.PRIVATE) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            for (uri in uris) {
                when (val result = backend.publish(uri, visibility)) {
                    is PublishResult.Success -> emitMessage(
                        if (visibility == FileVisibility.PUBLIC) "已公开「${result.file.name}」到公共频道"
                        else "已发布「${result.file.name}」"
                    )
                    is PublishResult.Failure -> emitMessage(result.message)
                }
            }
        }
    }

    /** Removes only the in-memory publish entry of a file published by this device. */
    fun removePublished(file: PublishedFile) = removePublished(listOf(file))

    fun removePublished(files: List<PublishedFile>) {
        if (files.isEmpty()) return
        var removed = 0
        for (file in files) {
            if (backend.unpublish(file.id)) removed++
        }
        emitMessage(if (removed > 0) "已移除 $removed 个文件，源文件保持不变" else "所选文件已不在发布列表中")
    }

    /** Adds or removes a local published file from the public channel (memory only). */
    fun setVisibility(file: PublishedFile, makePublic: Boolean) = setVisibility(listOf(file), makePublic)

    fun setVisibility(files: List<PublishedFile>, makePublic: Boolean) {
        if (files.isEmpty()) return
        val target = if (makePublic) FileVisibility.PUBLIC else FileVisibility.PRIVATE
        var changed = 0
        for (file in files) {
            if (backend.setPublishedVisibility(file.id, target)) changed++
        }
        if (changed > 0) {
            emitMessage("已将 $changed 个文件${if (makePublic) "公开到公共频道" else "设为私有"}")
        }
    }

    /** Copies this device's browser link (optionally anchored to one public file). */
    fun copyBrowserLink(fileId: String? = null) {
        val base = backend.browserUrl()
        if (base == null) {
            emitMessage("当前不在线，无法生成浏览器访问链接")
            return
        }
        val link = if (fileId.isNullOrBlank()) base else "$base?fileId=${Uri.encode(fileId)}"
        val clipboard = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            emitMessage("无法访问剪贴板")
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("轻舟公共频道", link))
        val fileName = fileId?.let { id -> publishedFiles.value.firstOrNull { it.id == id }?.name }
        emitMessage(
            if (fileName != null) "已复制「$fileName」的浏览器链接"
            else "已复制浏览器访问链接，同一局域网设备可打开"
        )
    }

    /** Downloads a remote public-channel file via the public content endpoint. */
    fun downloadPublicFile(item: PublicChannelItem) = downloadPublicFiles(listOf(item))

    fun downloadPublicFiles(items: List<PublicChannelItem>) {
        if (items.isEmpty()) return
        viewModelScope.launch {
            for (item in items) {
                if (item.isBrowserRelay) {
                    when (val outcome = backend.downloadLocalRelayFile(item.file.fileId)) {
                        is TransferOutcome.Completed -> {
                            backend.refreshDownloadHistory()
                            emitMessage("已下载「${outcome.savedFileName}」到 下载/轻舟")
                        }
                        is TransferOutcome.Failed -> emitMessage(outcome.userMessage)
                        is TransferOutcome.Cancelled -> {}
                    }
                    continue
                }
                if (item.isLocal) {
                    copyBrowserLink(item.file.fileId)
                    continue
                }
                recordConversation(item.deviceId, item.deviceName, item.platform, 45871, "下载「${item.file.name}」")
                val outcome = backend.downloadPublicRemoteFile(item.deviceId, item.file)
                if (outcome is TransferOutcome.Failed && outcome.transferId == null) {
                    emitMessage(outcome.userMessage)
                }
            }
        }
    }

    fun openDevice(device: NearbyDevice) {
        recordConversation(device.id, device.name, device.platform, device.httpPort, "查看文件")
        _remoteBrowser.value = RemoteBrowserState(device = device, loading = true)
        loadRemoteFiles(device)
    }

    fun refreshRemoteFiles() {
        val current = _remoteBrowser.value ?: return
        _remoteBrowser.value = current.copy(loading = true, error = null)
        loadRemoteFiles(current.device)
    }

    fun dismissRemoteFiles() {
        _remoteBrowser.value = null
    }

    private fun loadRemoteFiles(device: NearbyDevice) {
        viewModelScope.launch {
            val result = backend.listRemoteFiles(device.id)
            val current = _remoteBrowser.value
            if (current == null || current.device.id != device.id) return@launch
            _remoteBrowser.value = when (result) {
                is RemoteFilesOutcome.Success -> current.copy(loading = false, files = result.files, error = null)
                is RemoteFilesOutcome.Failed -> current.copy(loading = false, files = emptyList(), error = result.userMessage)
            }
        }
    }

    fun downloadRemoteFile(file: RemoteFileInfo) {
        val device = _remoteBrowser.value?.device ?: return
        downloadRemoteFiles(device, listOf(file))
        _remoteBrowser.value = null
    }

    fun downloadRemoteFiles(device: NearbyDevice, files: List<RemoteFileInfo>) {
        if (files.isEmpty()) return
        recordConversation(device.id, device.name, device.platform, device.httpPort, "下载 ${files.size} 个文件")
        viewModelScope.launch {
            for (file in files) {
                if (file.visibility == FileVisibility.PRIVATE) {
                    val key = "${device.id}:${file.fileId}"
                    if (!pendingPrivateRequests.add(key)) {
                        emitMessage("已发送「${file.name}」的下载申请，请等待对方处理")
                        continue
                    }
                    try {
                        val outcome = backend.downloadPrivateRemoteFile(device.id, file) {
                            emitMessage("已向「${device.name}」发送「${file.name}」的下载申请，等待对方同意")
                        }
                        if (outcome is TransferOutcome.Failed && outcome.transferId == null) {
                            emitMessage(outcome.userMessage)
                        }
                    } finally {
                        pendingPrivateRequests.remove(key)
                    }
                } else {
                    val outcome = backend.downloadRemoteFile(device.id, file)
                    // Pre-flight failures (offline, busy pair) do not produce a transfer snapshot.
                    if (outcome is TransferOutcome.Failed && outcome.transferId == null) {
                        emitMessage(outcome.userMessage)
                    }
                }
            }
        }
    }

    fun sendOffer(device: NearbyDevice, file: PublishedFile) = sendOffer(device, listOf(file))

    fun sendOffer(device: NearbyDevice, files: List<PublishedFile>) {
        if (files.isEmpty()) return
        recordConversation(device.id, device.name, device.platform, device.httpPort, "发送 ${files.size} 个通知")
        viewModelScope.launch {
            for (file in files) {
                when (val result = backend.sendOffer(device.id, file.id)) {
                    is OfferSendOutcome.Sent -> emitMessage("已向「${device.name}」发送接收通知，等待对方确认")
                    is OfferSendOutcome.Failed -> emitMessage(result.userMessage)
                }
            }
        }
    }

    fun acceptOffer(offer: IncomingOffer) {
        viewModelScope.launch {
            val outcome = backend.acceptOffer(offer.offerId)
            if (outcome is TransferOutcome.Failed && outcome.transferId == null) {
                emitMessage(outcome.userMessage)
            }
        }
    }

    fun rejectOffer(offer: IncomingOffer) {
        if (backend.rejectOffer(offer.offerId)) {
            emitMessage("已拒绝「${offer.fileName}」的接收邀请")
        }
    }

    fun approveDownloadRequest(request: IncomingDownloadRequest) {
        if (backend.approveDownloadRequest(request.requestId)) {
            emitMessage("已同意「${request.requesterDeviceName}」下载「${request.fileName}」")
        } else {
            emitMessage("文件已不可用，无法同意该下载申请")
        }
    }

    fun rejectDownloadRequest(request: IncomingDownloadRequest) {
        if (backend.rejectDownloadRequest(request.requestId)) {
            emitMessage("已拒绝「${request.requesterDeviceName}」的下载申请")
        }
    }

    fun cancelTransfer(transferId: String) {
        backend.cancelTransfer(transferId)
    }

    fun refreshDownloadHistory() = backend.refreshDownloadHistory()

    /**
     * Opens the app's receive directory through the standard Android directory-view contract
     * (`ACTION_VIEW` with a DocumentsContract directory URI). Different vendors ship different
     * file managers, so a legacy directory MIME is tried next; if no file manager handles either
     * intent, a system app chooser lets the user pick an app to open the downloaded file instead
     * of showing the recent-files document picker.
     */
    fun openDownloadLocation(context: Context, download: CompletedDownload) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
        val folderUri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:${Protocol.RECEIVE_RELATIVE_PATH}"
        )

        // 1) Android 统一目录视图接口：交给系统或厂商文件管理器浏览 Download/轻舟。
        val directoryIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(folderUri, DocumentsContract.Document.MIME_TYPE_DIR)
        }
        if (startResolvedIntent(context, directoryIntent, flags or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)) return

        // 2) 部分厂商/第三方文件管理器只识别旧的 resource/folder 目录类型。
        val legacyDirectoryIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(folderUri, "resource/folder")
        }
        if (startResolvedIntent(context, legacyDirectoryIntent, flags or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)) return

        // 3) 仍无法打开文件管理器：弹出系统应用选择器，让用户自己选择应用打开该文件。
        val fileIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(download.uri, resolveMimeType(context, download))
            addFlags(flags)
        }
        val chooser = Intent.createChooser(fileIntent, "选择应用打开「${download.name}」").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (runCatching { context.startActivity(chooser) }.isFailure) {
            emitMessage("没有可用于打开「${download.name}」的应用")
        }
    }

    private fun startResolvedIntent(context: Context, intent: Intent, flags: Int): Boolean {
        val canResolve = runCatching { intent.resolveActivity(context.packageManager) }.getOrNull() != null
        if (!canResolve) return false
        return runCatching { context.startActivity(Intent(intent).addFlags(flags)) }.isSuccess
    }

    private fun resolveMimeType(context: Context, download: CompletedDownload): String {
        val extension = download.name.substringAfterLast('.', "").lowercase()
        val fromName = if (extension.isEmpty()) null else
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        if (!fromName.isNullOrBlank()) return fromName
        val fromProvider = runCatching { context.contentResolver.getType(download.uri) }.getOrNull()
        if (!fromProvider.isNullOrBlank() && fromProvider != "application/octet-stream") return fromProvider
        return "*/*"
    }

    private fun emitMessage(text: String) {
        _messages.tryEmit(text)
    }
}
