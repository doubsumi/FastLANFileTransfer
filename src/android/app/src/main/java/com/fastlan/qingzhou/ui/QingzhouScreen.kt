package com.fastlan.qingzhou.ui

import android.content.res.Configuration
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.fastlan.qingzhou.R
import com.fastlan.qingzhou.backend.model.BackendStatus
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.IncomingOffer
import com.fastlan.qingzhou.backend.model.RemoteFileInfo
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.TransferDirection
import com.fastlan.qingzhou.backend.model.TransferPhase
import com.fastlan.qingzhou.backend.model.TransferSnapshot
import com.fastlan.qingzhou.model.NearbyDevice
import com.fastlan.qingzhou.model.Platform
import com.fastlan.qingzhou.model.PublishedFile
import com.fastlan.qingzhou.ui.theme.LocalAppExtraColors
import com.fastlan.qingzhou.ui.theme.QingzhouTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import java.util.Locale

// Shared shape tokens: modern rounded rectangles for cards/dialogs, capsules only for buttons.
private val CardShape = RoundedCornerShape(16.dp)
private val RowShape = RoundedCornerShape(12.dp)
private val InfoShape = RoundedCornerShape(14.dp)
private val DialogShape = RoundedCornerShape(20.dp)
private val SheetShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
private val CapsuleShape = RoundedCornerShape(50)
private val RowActionHeight = 40.dp

/**
 * Modern single-page mobile home:
 * header with live presence pill, permission/network banners, a "已发布" section whose cards expose
 * "移除" for files published by this device, a "附近设备" section, and a bottom transfer dock.
 * Remote files appear only inside a device bottom sheet with "下载" (never "移除").
 */
@Composable
fun QingzhouScreen(
    localNetworkAllowed: Boolean,
    deviceName: String,
    status: BackendStatus,
    publishedFiles: List<PublishedFile>,
    nearbyDevices: List<NearbyDevice>,
    publicChannel: List<PublicChannelItem>,
    incomingOffers: List<IncomingOffer>,
    activeTransfers: List<TransferSnapshot>,
    remoteBrowser: RemoteBrowserState?,
    messages: Flow<String>,
    onRequestPermission: () -> Unit,
    onSelectFiles: () -> Unit,
    onRemoveFile: (PublishedFile) -> Unit,
    onSetVisibility: (PublishedFile, Boolean) -> Unit,
    onCopyLink: (String?) -> Unit,
    onDownloadPublicFile: (PublicChannelItem) -> Unit,
    onViewDevice: (NearbyDevice) -> Unit,
    onRefreshRemoteFiles: () -> Unit,
    onDownloadRemoteFile: (RemoteFileInfo) -> Unit,
    onDismissRemoteFiles: () -> Unit,
    onSendOffer: (NearbyDevice, PublishedFile) -> Unit,
    onAcceptOffer: (IncomingOffer) -> Unit,
    onRejectOffer: (IncomingOffer) -> Unit,
    onCancelTransfer: (String) -> Unit,
    onRetryStart: () -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var offerTarget by remember { mutableStateOf<NearbyDevice?>(null) }

    suspend fun showSnackbar(text: String) {
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(text)
    }

    LaunchedEffect(messages) {
        messages.collectLatest { text ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(text)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    shape = InfoShape,
                    containerColor = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    actionColor = MaterialTheme.colorScheme.inversePrimary
                )
            }
        },
        bottomBar = {
            if (activeTransfers.isNotEmpty()) {
                TransferDock(activeTransfers, onCancelTransfer)
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "header") {
                HomeHeader(
                    deviceName = deviceName,
                    status = status,
                    localNetworkAllowed = localNetworkAllowed
                )
            }
            if (!localNetworkAllowed) {
                item(key = "permission-banner") {
                    PermissionBanner(onRequestPermission = onRequestPermission)
                }
            } else if (status.state == ServiceState.UNAVAILABLE) {
                item(key = "status-banner") {
                    StatusBanner(message = status.message, onRetry = onRetryStart)
                }
            }

            item(key = "published-header") {
                SectionHeader(
                    title = "已发布",
                    count = publishedFiles.size,
                    modifier = Modifier.padding(top = 8.dp),
                    action = {
                        FilledTonalButton(
                            onClick = onSelectFiles,
                            enabled = localNetworkAllowed,
                            shape = CapsuleShape,
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier.height(40.dp)
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("添加文件", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                )
            }
            if (publishedFiles.isEmpty()) {
                item(key = "published-empty") {
                    PublishedEmptyState(
                        enabled = localNetworkAllowed,
                        onSelectFiles = onSelectFiles
                    )
                }
            } else {
                items(publishedFiles, key = { it.id }) { file ->
                    PublishedFileCard(
                        file = file,
                        onRemove = { onRemoveFile(file) },
                        onToggleVisibility = { makePublic -> onSetVisibility(file, makePublic) },
                        onCopyLink = { onCopyLink(file.id) }
                    )
                }
            }

            item(key = "devices-header") {
                SectionHeader(
                    title = "附近设备",
                    count = nearbyDevices.size,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            if (nearbyDevices.isEmpty()) {
                item(key = "devices-empty") {
                    DevicesEmptyState(status = status, localNetworkAllowed = localNetworkAllowed)
                }
            } else {
                items(nearbyDevices, key = { it.id }) { device ->
                    NearbyDeviceCard(
                        device = device,
                        onViewFiles = { onViewDevice(device) },
                        onSendOffer = {
                            when {
                                !localNetworkAllowed -> {
                                    scope.launch { showSnackbar("需要局域网权限后才能发送通知") }
                                }
                                publishedFiles.isEmpty() -> {
                                    scope.launch { showSnackbar("请先添加要发布的文件") }
                                }
                                else -> offerTarget = device
                            }
                        }
                    )
                }
            }

            item(key = "public-header") {
                SectionHeader(
                    title = "公共频道",
                    count = publicChannel.size,
                    modifier = Modifier.padding(top = 8.dp),
                    action = {
                        FilledTonalButton(
                            onClick = { onCopyLink(null) },
                            shape = CapsuleShape,
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier.height(40.dp)
                        ) {
                            Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("复制链接", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                )
            }
            if (publicChannel.isEmpty()) {
                item(key = "public-empty") {
                    PublicChannelEmptyState(status = status, localNetworkAllowed = localNetworkAllowed)
                }
            } else {
                items(
                    publicChannel,
                    key = { (if (it.isLocal) "local:" else "remote:${it.deviceId}:") + it.file.fileId }
                ) { item ->
                    PublicChannelCard(
                        item = item,
                        onCopyLink = { onCopyLink(item.file.fileId) },
                        onDownload = { onDownloadPublicFile(item) }
                    )
                }
            }

            item(key = "footer") {
                Text(
                    text = "仅在同一局域网内传输 · 每个文件只创建一个接收文件",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp, bottom = 4.dp)
                )
            }
        }
    }

    incomingOffers.firstOrNull()?.let { offer ->
        IncomingOfferDialog(
            offer = offer,
            onAccept = { onAcceptOffer(offer) },
            onReject = { onRejectOffer(offer) }
        )
    }

    remoteBrowser?.let { state ->
        RemoteFilesSheet(
            state = state,
            onDismiss = onDismissRemoteFiles,
            onRetry = onRefreshRemoteFiles,
            onDownload = onDownloadRemoteFile
        )
    }

    offerTarget?.let { device ->
        OfferPickerSheet(
            device = device,
            files = publishedFiles,
            onDismiss = { offerTarget = null },
            onSend = { file ->
                offerTarget = null
                onSendOffer(device, file)
            }
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Header & banners
// ---------------------------------------------------------------------------------------------

@Composable
private fun HomeHeader(deviceName: String, status: BackendStatus, localNetworkAllowed: Boolean) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(R.drawable.brand_logo),
                contentDescription = null,
                modifier = Modifier
                    .size(44.dp)
                    .clip(RowShape)
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = "轻舟",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f)
            )
            StatusPill(status = status, localNetworkAllowed = localNetworkAllowed)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "本机 $deviceName · 轻舟局域网互传，离开应用将自动离线",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StatusPill(status: BackendStatus, localNetworkAllowed: Boolean) {
    val label: String
    val container: Color
    val content: Color
    val dot: Color
    when {
        !localNetworkAllowed -> {
            label = "需要局域网权限"
            container = MaterialTheme.colorScheme.errorContainer
            content = MaterialTheme.colorScheme.onErrorContainer
            dot = MaterialTheme.colorScheme.error
        }
        status.state == ServiceState.ONLINE -> {
            label = "在线（前台）"
            container = MaterialTheme.colorScheme.primaryContainer
            content = MaterialTheme.colorScheme.onPrimaryContainer
            dot = MaterialTheme.colorScheme.primary
        }
        status.state == ServiceState.STARTING -> {
            label = "正在启动"
            container = MaterialTheme.colorScheme.surfaceVariant
            content = MaterialTheme.colorScheme.onSurfaceVariant
            dot = MaterialTheme.colorScheme.outline
        }
        status.state == ServiceState.UNAVAILABLE -> {
            label = "网络不可用"
            container = MaterialTheme.colorScheme.errorContainer
            content = MaterialTheme.colorScheme.onErrorContainer
            dot = MaterialTheme.colorScheme.error
        }
        else -> {
            label = "未在线"
            container = MaterialTheme.colorScheme.surfaceVariant
            content = MaterialTheme.colorScheme.onSurfaceVariant
            dot = MaterialTheme.colorScheme.outline
        }
    }
    Surface(shape = CapsuleShape, color = container) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dot)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = content,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun PermissionBanner(onRequestPermission: () -> Unit) {
    Surface(
        shape = CardShape,
        color = MaterialTheme.colorScheme.errorContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "需要局域网权限",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "授予权限后才能发现附近设备并传输文件。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onRequestPermission,
                shape = CapsuleShape,
                contentPadding = PaddingValues(horizontal = 14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                modifier = Modifier.height(38.dp)
            ) {
                Text("授权", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun StatusBanner(message: String?, onRetry: () -> Unit) {
    Surface(
        shape = CardShape,
        color = MaterialTheme.colorScheme.errorContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Outlined.WifiOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "暂时无法在线",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = message ?: "请检查 Wi-Fi 或局域网连接后重试。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            TextButton(
                onClick = onRetry,
                shape = CapsuleShape,
                contentPadding = PaddingValues(horizontal = 12.dp),
                modifier = Modifier.height(RowActionHeight)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "重试",
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    count: Int,
    modifier: Modifier = Modifier,
    action: @Composable () -> Unit = {}
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground
        )
        if (count > 0) {
            Spacer(Modifier.width(8.dp))
            Surface(shape = CapsuleShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
        }
        Spacer(Modifier.weight(1f))
        action()
    }
}

// ---------------------------------------------------------------------------------------------
// Published files (local device) — removal is allowed here
// ---------------------------------------------------------------------------------------------

@Composable
private fun EmptyStateCard(
    icon: ImageVector,
    title: String,
    body: String,
    action: (@Composable () -> Unit)? = null
) {
    Surface(
        shape = CardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            PinkIconTile(icon = icon, size = 48.dp, iconSize = 24.dp)
            Spacer(Modifier.height(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (action != null) {
                Spacer(Modifier.height(14.dp))
                action()
            }
        }
    }
}

@Composable
private fun PublishedEmptyState(enabled: Boolean, onSelectFiles: () -> Unit) {
    EmptyStateCard(
        icon = Icons.AutoMirrored.Outlined.InsertDriveFile,
        title = "还没有发布文件",
        body = "选择手机里的文件，同一局域网内的设备就能看到并下载。文件不会被复制或移动。"
    ) {
        FilledTonalButton(
            onClick = onSelectFiles,
            enabled = enabled,
            shape = CapsuleShape,
            contentPadding = PaddingValues(horizontal = 18.dp),
            modifier = Modifier.height(RowActionHeight)
        ) {
            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("选择文件", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun PublishedFileCard(
    file: PublishedFile,
    onRemove: () -> Unit,
    onToggleVisibility: (Boolean) -> Unit,
    onCopyLink: () -> Unit
) {
    val isPublic = file.visibility == FileVisibility.PUBLIC
    Surface(
        shape = CardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FileTypeIcon(fileName = file.name, size = 44.dp, iconSize = 22.dp)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = formatFileSize(file.sizeBytes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "  ·  ",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (isPublic) "已公开到公共频道" else "仅本机可见",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isPublic) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = isPublic,
                    onCheckedChange = onToggleVisibility,
                    modifier = Modifier.semantics {
                        contentDescription = if (isPublic) "取消公开 ${file.name}" else "公开 ${file.name} 到公共频道"
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary,
                        uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                        uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                        uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant
                    )
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isPublic) {
                    TextButton(
                        onClick = onCopyLink,
                        shape = CapsuleShape,
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier.height(RowActionHeight),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("复制链接", style = MaterialTheme.typography.labelMedium)
                    }
                }
                TextButton(
                    onClick = onRemove,
                    shape = CapsuleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier.height(RowActionHeight),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                ) {
                    Text("移除", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Nearby devices
// ---------------------------------------------------------------------------------------------

@Composable
private fun NearbyDeviceCard(
    device: NearbyDevice,
    onViewFiles: () -> Unit,
    onSendOffer: () -> Unit
) {
    Surface(
        shape = CardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DeviceAvatar(platform = device.platform, size = 44.dp, iconSize = 22.dp)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = device.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "${platformLabel(device.platform)} · 在线",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = onViewFiles,
                    shape = CapsuleShape,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(RowActionHeight)
                ) {
                    Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("查看文件", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
                OutlinedButton(
                    onClick = onSendOffer,
                    shape = CapsuleShape,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .weight(1f)
                        .height(RowActionHeight)
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("发送通知", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun DevicesEmptyState(status: BackendStatus, localNetworkAllowed: Boolean) {
    val title: String
    val body: String
    val icon: ImageVector
    when {
        !localNetworkAllowed -> {
            title = "等待局域网权限"
            body = "授予局域网权限并保持应用在前台，即可发现同一局域网内的设备。"
            icon = Icons.Outlined.Lock
        }
        status.state == ServiceState.ONLINE -> {
            title = "正在发现附近设备…"
            body = "请确认对方已打开轻舟，并与本机连接同一个 Wi-Fi 或局域网。"
            icon = Icons.Outlined.Devices
        }
        status.state == ServiceState.STARTING -> {
            title = "正在准备上线…"
            body = "稍等片刻，上线后会自动发现附近设备。"
            icon = Icons.Outlined.Devices
        }
        else -> {
            title = "暂未发现在线设备"
            body = status.message ?: "请检查网络连接后重试。"
            icon = Icons.Outlined.WifiOff
        }
    }
    EmptyStateCard(icon = icon, title = title, body = body)
}

// ---------------------------------------------------------------------------------------------
// Public channel (aggregated across local public files and online peers)
// ---------------------------------------------------------------------------------------------

@Composable
private fun PublicChannelEmptyState(status: BackendStatus, localNetworkAllowed: Boolean) {
    val body = when {
        !localNetworkAllowed -> "授予局域网权限后，可把文件公开到公共频道，附近设备的公开文件也会显示在这里。"
        status.state == ServiceState.ONLINE -> "打开「已发布」里文件旁的开关，即可把文件公开到公共频道；附近设备公开的文件也会自动聚合到这里。"
        else -> "上线后，这里会显示本机及附近设备公开到公共频道的文件。"
    }
    EmptyStateCard(
        icon = Icons.Outlined.Public,
        title = "公共频道暂时空着",
        body = body
    )
}

@Composable
private fun PublicChannelCard(
    item: PublicChannelItem,
    onCopyLink: () -> Unit,
    onDownload: () -> Unit
) {
    Surface(
        shape = CardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FileTypeIcon(fileName = item.file.name, size = 44.dp, iconSize = 22.dp)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.file.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${formatFileSize(item.file.sizeBytes)} · ${if (item.isLocal) "本机" else item.deviceName} · ${platformLabel(item.platform)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            if (item.isLocal) {
                FilledTonalButton(
                    onClick = onCopyLink,
                    shape = CapsuleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier.height(RowActionHeight)
                ) {
                    Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("复制链接", style = MaterialTheme.typography.labelMedium)
                }
            } else {
                FilledTonalButton(
                    onClick = onDownload,
                    shape = CapsuleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier.height(RowActionHeight)
                ) {
                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("下载", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Bottom transfer dock (active transfers only, progress already throttled to <= 4 Hz)
// ---------------------------------------------------------------------------------------------

@Composable
private fun TransferDock(transfers: List<TransferSnapshot>, onCancel: (String) -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .navigationBarsPadding(),
        shape = CardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
        shadowElevation = 10.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "正在传输",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "${transfers.size} 个任务",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            transfers.forEach { snapshot ->
                TransferDockItem(snapshot = snapshot, onCancel = { onCancel(snapshot.transferId) })
            }
        }
    }
}

@Composable
private fun TransferDockItem(snapshot: TransferSnapshot, onCancel: () -> Unit) {
    val receive = snapshot.direction == TransferDirection.RECEIVE
    val total = snapshot.totalBytes
    val hasTotal = total != null && total > 0
    val fraction = if (hasTotal) {
        (snapshot.bytesTransferred.toDouble() / total!!.toDouble()).coerceIn(0.0, 1.0).toFloat()
    } else {
        0f
    }
    val connecting = snapshot.phase == TransferPhase.CONNECTING
    val statusLabel = when {
        connecting && receive -> "正在连接"
        connecting -> "正在准备发送"
        receive -> "正在接收"
        else -> "正在发送"
    }
    val progressText = if (hasTotal) {
        "${formatBytes(snapshot.bytesTransferred)} / ${formatBytes(total!!)}"
    } else {
        "已${if (receive) "接收" else "发送"} ${formatBytes(snapshot.bytesTransferred)}"
    }
    val percent = if (hasTotal) "${(fraction * 100).toInt()}%" else null
    val speedText = if (snapshot.bytesPerSecond > 0) "${formatBytes(snapshot.bytesPerSecond)}/s" else null
    val rightText = listOfNotNull(speedText, percent).joinToString(" · ")

    Row(verticalAlignment = Alignment.CenterVertically) {
        PinkIconTile(
            icon = if (receive) Icons.Rounded.Download else Icons.Rounded.Upload,
            size = 40.dp,
            iconSize = 20.dp
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "  ·  ${snapshot.peerDeviceName}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
            Spacer(Modifier.height(1.dp))
            Text(
                text = snapshot.fileName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(7.dp))
            if (connecting || !hasTotal) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            } else {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = progressText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (rightText.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = rightText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        OutlinedButton(
            onClick = onCancel,
            shape = CapsuleShape,
            contentPadding = PaddingValues(horizontal = 14.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
            modifier = Modifier.height(36.dp)
        ) {
            Text("取消", style = MaterialTheme.typography.labelMedium)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Incoming offer dialog
// ---------------------------------------------------------------------------------------------

@Composable
private fun IncomingOfferDialog(offer: IncomingOffer, onAccept: () -> Unit, onReject: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        shape = DialogShape,
        containerColor = MaterialTheme.colorScheme.surface,
        icon = {
            PinkIconTile(icon = Icons.Rounded.Download, size = 48.dp, iconSize = 24.dp)
        },
        title = {
            Text(
                text = "收到接收邀请",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "${offer.sourceDeviceName} 想向你发送文件",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(14.dp))
                Surface(
                    shape = RowShape,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FileTypeIcon(fileName = offer.fileName, size = 44.dp, iconSize = 22.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = offer.fileName,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = formatFileSize(offer.fileSize),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "点击“接收”后才会开始传输，文件将保存到 下载/轻舟。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onAccept,
                shape = CapsuleShape,
                contentPadding = PaddingValues(horizontal = 20.dp),
                modifier = Modifier.height(44.dp)
            ) {
                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("接收", style = MaterialTheme.typography.labelLarge)
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onReject,
                shape = CapsuleShape,
                contentPadding = PaddingValues(horizontal = 20.dp),
                modifier = Modifier.height(44.dp)
            ) {
                Text("拒绝", style = MaterialTheme.typography.labelLarge)
            }
        }
    )
}

// ---------------------------------------------------------------------------------------------
// Remote device files bottom sheet (download only — no remove for remote files)
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemoteFilesSheet(
    state: RemoteBrowserState,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onDownload: (RemoteFileInfo) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = SheetShape,
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DeviceAvatar(platform = state.device.platform, size = 44.dp, iconSize = 22.dp)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = state.device.name,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "对方发布的文件",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                CapsuleIconButton(
                    onClick = onDismiss,
                    icon = Icons.Rounded.Close,
                    contentDescription = "关闭"
                )
            }
            Spacer(Modifier.height(14.dp))
            when {
                state.loading -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 3.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "正在获取文件列表…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                state.error != null -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        PinkIconTile(icon = Icons.Outlined.WifiOff, size = 48.dp, iconSize = 24.dp)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "无法查看对方文件",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = state.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(14.dp))
                        FilledTonalButton(
                            onClick = onRetry,
                            shape = CapsuleShape,
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            modifier = Modifier.height(RowActionHeight)
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("重试", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                state.files.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        PinkIconTile(icon = Icons.Outlined.FolderOpen, size = 48.dp, iconSize = 24.dp)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "对方暂未发布文件",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "等对方在「已发布」中添加文件后再来查看吧。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(state.files, key = { it.fileId }) { file ->
                            RemoteFileRow(file = file, onDownload = { onDownload(file) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteFileRow(file: RemoteFileInfo, onDownload: () -> Unit) {
    Surface(
        shape = RowShape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FileTypeIcon(fileName = file.name, size = 44.dp, iconSize = 22.dp)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = formatFileSize(file.sizeBytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(
                onClick = onDownload,
                shape = CapsuleShape,
                contentPadding = PaddingValues(horizontal = 14.dp),
                modifier = Modifier.height(RowActionHeight)
            ) {
                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text("下载", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Send offer: pick one published file for a chosen device
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OfferPickerSheet(
    device: NearbyDevice,
    files: List<PublishedFile>,
    onDismiss: () -> Unit,
    onSend: (PublishedFile) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedId by remember(device.id) { mutableStateOf(files.firstOrNull()?.id) }
    val selectedFile = files.firstOrNull { it.id == selectedId } ?: files.firstOrNull()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = SheetShape,
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp)
        ) {
            Text(
                text = "发送接收通知",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "选择一个本机已发布的文件发给「${device.name}」。对方点击接收后才会开始传输。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(14.dp))
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 330.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(files, key = { it.id }) { file ->
                    val selected = file.id == selectedFile?.id
                    Surface(
                        onClick = { selectedId = file.id },
                        shape = RowShape,
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        border = if (selected) {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                        } else {
                            null
                        }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = null,
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = MaterialTheme.colorScheme.primary,
                                    unselectedColor = MaterialTheme.colorScheme.outline
                                )
                            )
                            Spacer(Modifier.width(4.dp))
                            FileTypeIcon(fileName = file.name, size = 44.dp, iconSize = 22.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = file.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = formatFileSize(file.sizeBytes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = CapsuleShape,
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Text("取消", style = MaterialTheme.typography.labelLarge)
                }
                Button(
                    onClick = { selectedFile?.let(onSend) },
                    enabled = selectedFile != null,
                    shape = CapsuleShape,
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("发送通知", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Small shared pieces & formatting
// ---------------------------------------------------------------------------------------------

@Composable
private fun PinkIconTile(
    icon: ImageVector,
    size: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier
) {
    val extra = LocalAppExtraColors.current
    Box(
        modifier = modifier
            .size(size)
            .clip(RowShape)
            .background(extra.iconContainer),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = extra.iconContent,
            modifier = Modifier.size(iconSize)
        )
    }
}

@Composable
private fun CapsuleIconButton(
    onClick: () -> Unit,
    icon: ImageVector,
    contentDescription: String
) {
    Surface(
        onClick = onClick,
        shape = CapsuleShape,
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Box(
            modifier = Modifier.size(width = 44.dp, height = 34.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun FileTypeIcon(fileName: String, size: Dp, iconSize: Dp) {
    PinkIconTile(icon = iconForFile(fileName), size = size, iconSize = iconSize)
}

@Composable
private fun DeviceAvatar(platform: Platform, size: Dp, iconSize: Dp) {
    val icon = when (platform) {
        Platform.WINDOWS -> Icons.Outlined.Computer
        Platform.ANDROID -> Icons.Outlined.Smartphone
    }
    PinkIconTile(icon = icon, size = size, iconSize = iconSize)
}

private fun iconForFile(fileName: String): ImageVector {
    val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return when (extension) {
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif" -> Icons.Outlined.Image
        "mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v" -> Icons.Outlined.VideoLibrary
        "mp3", "wav", "flac", "aac", "m4a", "ogg", "opus" -> Icons.Outlined.MusicNote
        "pdf" -> Icons.Outlined.PictureAsPdf
        "txt", "md", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "rtf" -> Icons.Outlined.Description
        "zip", "rar", "7z", "tar", "gz", "bz2" -> Icons.Outlined.FolderZip
        else -> Icons.AutoMirrored.Outlined.InsertDriveFile
    }
}

private fun platformLabel(platform: Platform): String = when (platform) {
    Platform.WINDOWS -> "Windows 电脑"
    Platform.ANDROID -> "Android 设备"
}

private fun formatFileSize(bytes: Long?): String =
    if (bytes == null || bytes < 0) "大小未知" else formatBytes(bytes)

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

// ---------------------------------------------------------------------------------------------
// Previews (Android Studio layout preview; no backend or network needed)
// ---------------------------------------------------------------------------------------------

@Preview(name = "Home light", showBackground = true, widthDp = 390, heightDp = 860)
@Composable
private fun HomeLightPreview() {
    QingzhouTheme(darkTheme = false) {
        QingzhouScreen(
            localNetworkAllowed = true,
            deviceName = "Pixel 9",
            status = BackendStatus(ServiceState.ONLINE, null, 45871),
            publishedFiles = listOf(
                PublishedFile("file-1", "旅行照片原图.zip", 128_450_000L, Uri.EMPTY, FileVisibility.PUBLIC),
                PublishedFile("file-2", "报销明细.pdf", 2_345_678L, Uri.EMPTY),
                PublishedFile("file-3", "未知大小文件", null, Uri.EMPTY)
            ),
            nearbyDevices = listOf(
                NearbyDevice("dev-1", "DESKTOP-ABC", Platform.WINDOWS, 45871, 0L),
                NearbyDevice("dev-2", "小米 15", Platform.ANDROID, 45872, 0L)
            ),
            publicChannel = listOf(
                PublicChannelItem("local", "Pixel 9", Platform.ANDROID, RemoteFileInfo("file-1", "旅行照片原图.zip", 128_450_000L), isLocal = true),
                PublicChannelItem("dev-1", "DESKTOP-ABC", Platform.WINDOWS, RemoteFileInfo("r-1", "项目资料.zip", 88_000_000L), isLocal = false)
            ),
            incomingOffers = emptyList(),
            activeTransfers = listOf(
                TransferSnapshot(
                    transferId = "t-1",
                    direction = TransferDirection.RECEIVE,
                    phase = TransferPhase.TRANSFERRING,
                    fileName = "设计稿.psd",
                    peerDeviceId = "dev-1",
                    peerDeviceName = "DESKTOP-ABC",
                    bytesTransferred = 18_400_000L,
                    totalBytes = 42_000_000L,
                    bytesPerSecond = 6_200_000L,
                    startedAtEpochMillis = 0L
                )
            ),
            remoteBrowser = null,
            messages = emptyFlow(),
            onRequestPermission = {},
            onSelectFiles = {},
            onRemoveFile = {},
            onSetVisibility = { _, _ -> },
            onCopyLink = {},
            onDownloadPublicFile = {},
            onViewDevice = {},
            onRefreshRemoteFiles = {},
            onDownloadRemoteFile = {},
            onDismissRemoteFiles = {},
            onSendOffer = { _, _ -> },
            onAcceptOffer = {},
            onRejectOffer = {},
            onCancelTransfer = {},
            onRetryStart = {},
        )
    }
}

@Preview(name = "Empty / permission light", showBackground = true, widthDp = 390, heightDp = 800)
@Composable
private fun HomePermissionPreview() {
    QingzhouTheme(darkTheme = false) {
        QingzhouScreen(
            localNetworkAllowed = false,
            deviceName = "Pixel 9",
            status = BackendStatus(ServiceState.OFFLINE),
            publishedFiles = emptyList(),
            nearbyDevices = emptyList(),
            publicChannel = emptyList(),
            incomingOffers = emptyList(),
            activeTransfers = emptyList(),
            remoteBrowser = null,
            messages = emptyFlow(),
            onRequestPermission = {},
            onSelectFiles = {},
            onRemoveFile = {},
            onSetVisibility = { _, _ -> },
            onCopyLink = {},
            onDownloadPublicFile = {},
            onViewDevice = {},
            onRefreshRemoteFiles = {},
            onDownloadRemoteFile = {},
            onDismissRemoteFiles = {},
            onSendOffer = { _, _ -> },
            onAcceptOffer = {},
            onRejectOffer = {},
            onCancelTransfer = {},
            onRetryStart = {},
        )
    }
}

@Preview(name = "Home dark", showBackground = true, widthDp = 390, heightDp = 860, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun HomeDarkPreview() {
    QingzhouTheme(darkTheme = true) {
        QingzhouScreen(
            localNetworkAllowed = true,
            deviceName = "Pixel 9",
            status = BackendStatus(ServiceState.ONLINE, null, 45871),
            publishedFiles = listOf(
                PublishedFile("file-1", "旅行照片原图.zip", 128_450_000L, Uri.EMPTY),
                PublishedFile("file-2", "报销明细.pdf", 2_345_678L, Uri.EMPTY)
            ),
            nearbyDevices = listOf(
                NearbyDevice("dev-1", "DESKTOP-ABC", Platform.WINDOWS, 45871, 0L)
            ),
            publicChannel = listOf(
                PublicChannelItem("local", "Pixel 9", Platform.ANDROID, RemoteFileInfo("file-1", "旅行照片原图.zip", 128_450_000L), isLocal = true),
                PublicChannelItem("dev-1", "DESKTOP-ABC", Platform.WINDOWS, RemoteFileInfo("r-1", "项目资料.zip", 88_000_000L), isLocal = false)
            ),
            incomingOffers = emptyList(),
            activeTransfers = emptyList(),
            remoteBrowser = RemoteBrowserState(
                device = NearbyDevice("dev-1", "DESKTOP-ABC", Platform.WINDOWS, 45871, 0L),
                loading = false,
                files = listOf(
                    RemoteFileInfo("r-1", "项目资料.zip", 88_000_000L),
                    RemoteFileInfo("r-2", "会议纪要.docx", 120_000L)
                )
            ),
            messages = emptyFlow(),
            onRequestPermission = {},
            onSelectFiles = {},
            onRemoveFile = {},
            onSetVisibility = { _, _ -> },
            onCopyLink = {},
            onDownloadPublicFile = {},
            onViewDevice = {},
            onRefreshRemoteFiles = {},
            onDownloadRemoteFile = {},
            onDismissRemoteFiles = {},
            onSendOffer = { _, _ -> },
            onAcceptOffer = {},
            onRejectOffer = {},
            onCancelTransfer = {},
            onRetryStart = {},
        )
    }
}
