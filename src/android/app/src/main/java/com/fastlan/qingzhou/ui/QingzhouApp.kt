package com.fastlan.qingzhou.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Download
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
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastlan.qingzhou.R
import com.fastlan.qingzhou.backend.model.BackendStatus
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.IncomingDownloadRequest
import com.fastlan.qingzhou.backend.model.IncomingOffer
import com.fastlan.qingzhou.backend.model.RemoteFileInfo
import com.fastlan.qingzhou.backend.model.ServiceState
import com.fastlan.qingzhou.backend.model.TransferDirection
import com.fastlan.qingzhou.backend.model.TransferPhase
import com.fastlan.qingzhou.backend.model.TransferSnapshot
import com.fastlan.qingzhou.model.NearbyDevice
import com.fastlan.qingzhou.model.Platform
import com.fastlan.qingzhou.model.PublishedFile
import com.fastlan.qingzhou.platform.CompletedDownload
import com.fastlan.qingzhou.ui.settings.AppearanceMode
import com.fastlan.qingzhou.ui.settings.AppSettings
import com.fastlan.qingzhou.ui.theme.LocalAppExtraColors
import com.fastlan.qingzhou.ui.theme.LocalGlowStrength
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

private val CardShape = RoundedCornerShape(16.dp)
private val RowShape = RoundedCornerShape(12.dp)
private val InfoShape = RoundedCornerShape(14.dp)
private val DialogShape = RoundedCornerShape(20.dp)
private val SheetShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
private val CapsuleShape = RoundedCornerShape(50)

/** Subtle luminous rim on every card/border once background opacity exceeds 80%. */
@Composable
private fun Modifier.glowBorder(shape: Shape, width: Dp = 1.dp): Modifier {
    val glow = LocalGlowStrength.current
    if (glow <= 0f) return this
    val glowColor = Color.White.copy(alpha = (0.18f + 0.32f * glow))
    return this
        .shadow(elevation = (2f + 4f * glow).dp, shape = shape, ambientColor = glowColor, spotColor = glowColor)
        .border(width, glowColor, shape)
}

/** Drop-in Card wrapper that adds the high-opacity border glow to every panel consistently. */
@Composable
private fun Card(
    modifier: Modifier = Modifier,
    shape: Shape = CardShape,
    colors: CardColors = CardDefaults.cardColors(),
    content: @Composable ColumnScope.() -> Unit
) {
    androidx.compose.material3.Card(
        modifier = modifier.glowBorder(shape),
        shape = shape,
        colors = colors,
        content = content
    )
}

private enum class MainTab(val label: String, val icon: ImageVector) {
    CONVERSATIONS("会话", Icons.Rounded.ChatBubbleOutline),
    NEARBY("附近", Icons.Outlined.Devices),
    HISTORY("下载", Icons.Outlined.Download),
    PUBLISH("添加", Icons.Rounded.Add)
}

private sealed interface SubPage {
    data object PublicChannel : SubPage
    data class DeviceFiles(val deviceId: String, val name: String, val platform: Platform) : SubPage
}

private fun publicKey(item: PublicChannelItem): String = when {
    item.isBrowserRelay -> "U:${item.file.fileId}"
    item.isLocal -> "L:${item.file.fileId}"
    else -> "R:${item.deviceId}:${item.file.fileId}"
}

/**
 * Modular mobile shell: four full-page bottom tabs (会话 / 附近 / 下载 / 添加), a bottom-left
 * settings icon opening a left drawer, full-page subviews for the public channel and peer files,
 * global incoming-offer dialogs, transfer dock and multi-select batch actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QingzhouApp(
    viewModel: MainViewModel,
    localNetworkAllowed: Boolean,
    onRequestPermission: () -> Unit,
    onSelectFiles: (FileVisibility) -> Unit,
    onPickBackground: () -> Unit
) {
    val context = LocalContext.current
    val status by viewModel.status.collectAsStateWithLifecycle()
    val publishedFiles by viewModel.publishedFiles.collectAsStateWithLifecycle()
    val nearbyDevices by viewModel.nearbyDevices.collectAsStateWithLifecycle()
    val publicChannel by viewModel.publicChannel.collectAsStateWithLifecycle()
    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val downloadHistory by viewModel.downloadHistory.collectAsStateWithLifecycle()
    val incomingOffers by viewModel.incomingOffers.collectAsStateWithLifecycle()
    val incomingDownloadRequests by viewModel.incomingDownloadRequests.collectAsStateWithLifecycle()
    val transfers by viewModel.transfers.collectAsStateWithLifecycle()
    val remoteBrowser by viewModel.remoteBrowser.collectAsStateWithLifecycle()
    val settings by viewModel.settingsStore.state.collectAsStateWithLifecycle()

    var tab by rememberSaveable { mutableStateOf(MainTab.CONVERSATIONS) }
    var subPage by remember { mutableStateOf<SubPage?>(null) }
    var drawerOpen by remember { mutableStateOf(false) }
    var offerTarget by remember { mutableStateOf<NearbyDevice?>(null) }
    var offlineBanner by remember { mutableStateOf(false) }

    // Only show the "sharing stopped" banner when the engine stays offline after startup, so a
    // cold start (before the foreground service flips the state to STARTING/ONLINE) does not flash.
    LaunchedEffect(status.state, localNetworkAllowed) {
        if (localNetworkAllowed && status.state == ServiceState.OFFLINE) {
            delay(900)
            offlineBanner = status.state == ServiceState.OFFLINE
        } else {
            offlineBanner = false
        }
    }

    var selectedPublished by remember { mutableStateOf(setOf<String>()) }
    var selectedPublic by remember { mutableStateOf(setOf<String>()) }
    var selectedRemote by remember { mutableStateOf(setOf<String>()) }
    var selectedOfferFiles by remember { mutableStateOf(setOf<String>()) }

    LaunchedEffect(publishedFiles) {
        val valid = publishedFiles.map { it.id }.toSet()
        selectedPublished = selectedPublished intersect valid
        selectedOfferFiles = selectedOfferFiles intersect valid
    }
    LaunchedEffect(publicChannel) {
        val valid = publicChannel.map(::publicKey).toSet()
        selectedPublic = selectedPublic intersect valid
    }
    LaunchedEffect(remoteBrowser) {
        selectedRemote = emptySet()
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        viewModel.messages.collectLatest { text ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(text)
        }
    }

    val activeTransfers = transfers.filter { it.isActive }

    val customBackground = remember(settings.backgroundUri) {
        val uri = settings.backgroundUri ?: return@remember null
        runCatching {
            context.contentResolver.openInputStream(Uri.parse(uri))?.use { stream ->
                BitmapFactory.decodeStream(stream)?.asImageBitmap()
            }
        }.getOrNull()
    }

    // Status bar insets are consumed exactly once here. Scaffold is told not to consume any
    // system insets, otherwise its own top inset plus statusBarsPadding() duplicates the bar.
    Box(Modifier.fillMaxSize().statusBarsPadding()) {
        if (customBackground != null) {
            Image(
                bitmap = customBackground,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = settings.backgroundOpacity,
                modifier = Modifier.fillMaxSize()
            )
        }
        Scaffold(
            contentWindowInsets = WindowInsets(0),
            containerColor = Color.Transparent,
            snackbarHost = {
                SnackbarHost(snackbarHostState) { data ->
                    Snackbar(
                        snackbarData = data,
                        shape = InfoShape,
                        containerColor = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface
                    )
                }
            },
            bottomBar = {
                Column {
                    if (activeTransfers.isNotEmpty()) {
                        TransferDock(activeTransfers, viewModel::cancelTransfer)
                    }
                    BottomNavBar(
                        currentTab = tab,
                        subPageActive = subPage != null,
                        onTab = { selected ->
                            tab = selected
                            subPage = null
                        }
                    )
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                val sub = subPage
                if (sub != null) {
                    when (sub) {
                        SubPage.PublicChannel -> PublicChannelPage(
                            deviceName = viewModel.deviceName,
                            status = status,
                            items = publicChannel,
                            selected = selectedPublic,
                            onToggle = { key -> selectedPublic = selectedPublic.toggle(key) },
                            onSelectAll = { selectAll ->
                                selectedPublic = if (selectAll) publicChannel.map(::publicKey).toSet() else emptySet()
                            },
                            onBack = { subPage = null },
                            onSelectFiles = { onSelectFiles(FileVisibility.PUBLIC) },
                            onCopyLink = viewModel::copyBrowserLink,
                            onDownload = viewModel::downloadPublicFiles,
                            onStartSharing = viewModel::retryStart,
                            onStopSharing = viewModel::stopSharing
                        )
                        is SubPage.DeviceFiles -> DeviceFilesPage(
                            state = remoteBrowser?.takeIf { it.device.id == sub.deviceId },
                            title = sub.name,
                            platform = sub.platform,
                            selected = selectedRemote,
                            onToggle = { key -> selectedRemote = selectedRemote.toggle(key) },
                            onSelectAll = { selectAll ->
                                selectedRemote = if (selectAll) remoteBrowser?.files?.map { it.fileId }?.toSet().orEmpty() else emptySet()
                            },
                            onBack = { subPage = null },
                            onRefresh = viewModel::refreshRemoteFiles,
                            onDownload = viewModel::downloadRemoteFiles
                        )
                    }
                } else {
                    HomeHeader(
                        deviceName = viewModel.deviceName,
                        status = status,
                        localNetworkAllowed = localNetworkAllowed,
                        onOpenSettings = { drawerOpen = true }
                    )
                    if (!localNetworkAllowed) {
                        PermissionBanner(onRequestPermission)
                    } else if (status.state == ServiceState.UNAVAILABLE) {
                        StatusBanner(status.message, viewModel::retryStart)
                    } else if (offlineBanner) {
                        StatusBanner(
                            "局域网共享已停止，附近设备无法访问公共频道",
                            viewModel::retryStart,
                            actionLabel = "开启共享"
                        )
                    }
                    when (tab) {
                        MainTab.CONVERSATIONS -> ConversationsPage(
                            conversations = conversations,
                            nearbyDevices = nearbyDevices,
                            publicCount = publicChannel.size,
                            onOpenPublic = { subPage = SubPage.PublicChannel },
                            onOpenConversation = { entry ->
                                val device = nearbyDevices.firstOrNull { it.id == entry.deviceId }
                                if (device != null) {
                                    viewModel.openDevice(device)
                                }
                                subPage = SubPage.DeviceFiles(entry.deviceId, entry.name, entry.platform)
                            }
                        )
                        MainTab.NEARBY -> NearbyPage(
                            nearbyDevices = nearbyDevices,
                            status = status,
                            localNetworkAllowed = localNetworkAllowed,
                            publishedFiles = publishedFiles,
                            onViewDevice = { device ->
                                viewModel.openDevice(device)
                                subPage = SubPage.DeviceFiles(device.id, device.name, device.platform)
                            },
                            onSendOffer = { device -> offerTarget = device }
                        )
                        MainTab.HISTORY -> HistoryPage(
                            history = downloadHistory,
                            onRefresh = viewModel::refreshDownloadHistory,
                            onOpenLocation = { viewModel.openDownloadLocation(context, it) }
                        )
                        MainTab.PUBLISH -> PublishPage(
                            localNetworkAllowed = localNetworkAllowed,
                            publishedFiles = publishedFiles,
                            selected = selectedPublished,
                            onToggle = { key -> selectedPublished = selectedPublished.toggle(key) },
                            onSelectAll = { selectAll ->
                                selectedPublished = if (selectAll) publishedFiles.map { it.id }.toSet() else emptySet()
                            },
                            onSelectFiles = { onSelectFiles(FileVisibility.PRIVATE) },
                            onRemove = viewModel::removePublished,
                            onSetVisibility = viewModel::setVisibility,
                            onCopyLink = viewModel::copyBrowserLink,
                            onSendOffer = { device -> offerTarget = device },
                            nearbyDevices = nearbyDevices
                        )
                    }
                }
            }
        }

        // 左侧设置抽屉
        if (drawerOpen) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.35f))
                    .clickable { drawerOpen = false }
            )
            SettingsDrawer(
                settings = settings,
                onUpdate = viewModel.settingsStore::update,
                onPickBackground = onPickBackground,
                onClose = { drawerOpen = false },
                modifier = Modifier
                    .fillMaxWidth(0.84f)
                    .fillMaxHeight()
                    .align(Alignment.TopStart)
            )
        }
    }

    val activeOffer = incomingOffers.firstOrNull()
    val activeDownloadRequest = incomingDownloadRequests.firstOrNull()
    if (activeOffer != null) {
        IncomingOfferDialog(
            offer = activeOffer,
            onAccept = viewModel::acceptOffer,
            onReject = viewModel::rejectOffer
        )
    } else if (activeDownloadRequest != null) {
        IncomingDownloadRequestDialog(
            request = activeDownloadRequest,
            onApprove = viewModel::approveDownloadRequest,
            onReject = viewModel::rejectDownloadRequest
        )
    }

    offerTarget?.let { device ->
        OfferPickerSheet(
            device = device,
            files = publishedFiles,
            selected = selectedOfferFiles,
            onToggle = { key -> selectedOfferFiles = selectedOfferFiles.toggle(key) },
            onDismiss = { offerTarget = null },
            onSend = { files ->
                offerTarget = null
                viewModel.sendOffer(device, files)
            }
        )
    }
}

private fun <T> Set<T>.toggle(item: T): Set<T> = if (item in this) this - item else this + item

// ---------------------------------------------------------------------------------------------
// Bottom navigation (4 full pages; flat bar, no rounded top edge, no icon background/indicator)
// ---------------------------------------------------------------------------------------------

@Composable
private fun BottomNavBar(
    currentTab: MainTab,
    subPageActive: Boolean,
    onTab: (MainTab) -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RectangleShape,
        shadowElevation = 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
    ) {
        Column {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant)
                    .glowBorder(RectangleShape, width = 0.dp)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MainTab.entries.forEach { item ->
                    val active = !subPageActive && currentTab == item
                    val tint = if (active) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { onTab(item) }
                            )
                            .padding(vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            item.icon,
                            contentDescription = item.label,
                            tint = tint,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            item.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = tint,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Shared primitives (existing style)
// ---------------------------------------------------------------------------------------------

@Composable
private fun SectionHeader(
    title: String,
    count: Int? = null,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1)
        if (count != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                "$count",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .clip(CapsuleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 9.dp, vertical = 2.dp)
            )
        }
        Spacer(Modifier.weight(1f))
        action?.invoke()
    }
}

@Composable
private fun CapsuleActionButton(
    text: String,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    compact: Boolean = false,
    onClick: () -> Unit
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = CapsuleShape,
        contentPadding = PaddingValues(horizontal = if (compact) 12.dp else 14.dp),
        modifier = Modifier.height(if (compact) 34.dp else 38.dp)
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(text, style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun PinkIconTile(
    icon: ImageVector,
    size: Dp = 42.dp,
    iconSize: Dp = 21.dp
) {
    Box(
        Modifier
            .size(size)
            .clip(RowShape)
            .background(LocalAppExtraColors.current.iconContainer),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = null, tint = LocalAppExtraColors.current.iconContent, modifier = Modifier.size(iconSize))
    }
}

@Composable
private fun DeviceAvatar(platform: Platform, size: Dp = 42.dp, iconSize: Dp = 21.dp) {
    PinkIconTile(
        icon = if (platform == Platform.WINDOWS) Icons.Outlined.Computer else Icons.Outlined.Smartphone,
        size = size,
        iconSize = iconSize
    )
}

@Composable
private fun FileTypeIcon(fileName: String, size: Dp = 40.dp, iconSize: Dp = 20.dp) {
    PinkIconTile(icon = iconForFile(fileName), size = size, iconSize = iconSize)
}

private fun iconForFile(fileName: String): ImageVector {
    val extension = fileName.substringAfterLast('.', "").lowercase()
    return when (extension) {
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic" -> Icons.Outlined.Image
        "mp4", "mkv", "avi", "mov", "webm" -> Icons.Outlined.VideoLibrary
        "mp3", "wav", "flac", "aac", "m4a" -> Icons.Outlined.MusicNote
        "pdf" -> Icons.Outlined.PictureAsPdf
        "zip", "rar", "7z", "tar", "gz" -> Icons.Outlined.FolderZip
        "" -> Icons.Outlined.FolderOpen
        else -> Icons.AutoMirrored.Outlined.InsertDriveFile
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(Locale.US, kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f MB".format(Locale.US, mb)
    return "%.2f GB".format(Locale.US, mb / 1024.0)
}

private fun formatFileSize(bytes: Long?): String = bytes?.let { formatBytes(it) } ?: "大小未知"

private fun formatTime(millis: Long): String {
    if (millis <= 0) return ""
    return SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(millis))
}

// ---------------------------------------------------------------------------------------------
// Header & banners
// ---------------------------------------------------------------------------------------------

@Composable
private fun HomeHeader(
    deviceName: String,
    status: BackendStatus,
    localNetworkAllowed: Boolean,
    onOpenSettings: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 20.dp, top = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = painterResource(R.drawable.brand_logo),
            contentDescription = "打开设置",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onOpenSettings)
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("轻舟", style = MaterialTheme.typography.headlineSmall)
            Text(
                deviceName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        StatusPill(status, localNetworkAllowed)
    }
}

@Composable
private fun StatusPill(status: BackendStatus, localNetworkAllowed: Boolean) {
    val (text, color) = when {
        !localNetworkAllowed -> "需要权限" to MaterialTheme.colorScheme.error
        status.state == ServiceState.ONLINE -> "在线" to MaterialTheme.colorScheme.primary
        status.state == ServiceState.STARTING -> "启动中" to MaterialTheme.colorScheme.secondary
        status.state == ServiceState.UNAVAILABLE -> "不可用" to MaterialTheme.colorScheme.error
        else -> "发现中" to MaterialTheme.colorScheme.secondary
    }
    Row(
        modifier = Modifier
            .clip(CapsuleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .glowBorder(CapsuleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PermissionBanner(onRequestPermission: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
        shape = InfoShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.WifiOff, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.width(10.dp))
            Text(
                "需要局域网权限才能发现附近设备",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onRequestPermission) { Text("授权", color = MaterialTheme.colorScheme.onErrorContainer) }
        }
    }
}

@Composable
private fun StatusBanner(message: String?, onRetry: () -> Unit, actionLabel: String = "重试") {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
        shape = InfoShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.width(10.dp))
            Text(
                message ?: "局域网服务不可用",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onRetry) { Text(actionLabel, color = MaterialTheme.colorScheme.onErrorContainer) }
        }
    }
}

@Composable
private fun EmptyStateCard(title: String, detail: String, icon: ImageVector = Icons.Outlined.FolderOpen) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = CardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 32.dp, horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            PinkIconTile(icon, size = 52.dp, iconSize = 24.dp)
            Spacer(Modifier.height(12.dp))
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun BatchBar(
    count: Int,
    actions: @Composable () -> Unit,
    onClear: () -> Unit
) {
    if (count <= 0) return
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RowShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("已选 $count 项", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = onClear) { Text("清空", style = MaterialTheme.typography.labelMedium) }
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                actions()
            }
        }
    }
}

@Composable
private fun SelectAllRow(checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onToggle,
            modifier = Modifier.size(36.dp),
            colors = CheckboxDefaults.colors(
                checkedColor = MaterialTheme.colorScheme.primary,
                uncheckedColor = MaterialTheme.colorScheme.outline
            )
        )
        Text("全选", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---------------------------------------------------------------------------------------------
// Page 1: Conversations (pinned public channel + interacted devices)
// ---------------------------------------------------------------------------------------------

@Composable
private fun ConversationsPage(
    conversations: List<ConversationEntry>,
    nearbyDevices: List<NearbyDevice>,
    publicCount: Int,
    onOpenPublic: () -> Unit,
    onOpenConversation: (ConversationEntry) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "conversations-header") {
            SectionHeader("会话", conversations.size + 1, modifier = Modifier.padding(top = 4.dp))
        }
        item(key = "public-conversation") {
            Card(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenPublic),
                shape = CardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f))
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    PinkIconTile(Icons.Outlined.Public, size = 46.dp, iconSize = 23.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("公共频道", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(6.dp))
                            Text("置顶", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "本机与附近设备的公开文件 · $publicCount 个文件，可在此上传",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Outlined.Send,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        if (conversations.isEmpty()) {
            item(key = "conversations-empty") {
                EmptyStateCard(
                    title = "还没有设备会话",
                    detail = "收到其他设备的通知、查看对方文件或发送通知后，会自动出现在这里。",
                    icon = Icons.Rounded.ChatBubbleOutline
                )
            }
        } else {
            items(conversations, key = { it.deviceId }) { entry ->
                val online = nearbyDevices.any { it.id == entry.deviceId }
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { onOpenConversation(entry) },
                    shape = CardShape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        DeviceAvatar(entry.platform, size = 44.dp, iconSize = 22.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    entry.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.width(8.dp))
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(if (online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "${if (online) "在线" else "离线"} · ${entry.lastPreview}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            formatTime(entry.lastInteractionEpochMillis),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Public channel full page (upload + multi-select batch download)
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PublicChannelPage(
    deviceName: String,
    status: BackendStatus,
    items: List<PublicChannelItem>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onSelectAll: (Boolean) -> Unit,
    onBack: () -> Unit,
    onSelectFiles: () -> Unit,
    onCopyLink: (String?) -> Unit,
    onDownload: (List<PublicChannelItem>) -> Unit,
    onStartSharing: () -> Unit,
    onStopSharing: () -> Unit
) {
    val allSelected = items.isNotEmpty() && selected.size == items.size
    Column(Modifier.fillMaxSize()) {
        PageHeader(
            title = "公共频道",
            subtitle = "$deviceName · 点击面板空白处或「上传文件」公开本机文件",
            onBack = onBack,
            actions = {
                if (status.state == ServiceState.ONLINE) {
                    CapsuleActionButton("停止共享", Icons.Outlined.Public, compact = true) { onStopSharing() }
                } else {
                    CapsuleActionButton("开启共享", Icons.Outlined.Public, compact = true) { onStartSharing() }
                }
                Spacer(Modifier.width(8.dp))
                CapsuleActionButton("复制链接", Icons.Outlined.Link, compact = true) { onCopyLink(null) }
            }
        )
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .weight(1f)
                .clickable(interactionSource = androidx.compose.foundation.interaction.MutableInteractionSource(),
                    indication = null, onClick = onSelectFiles),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "public-actions") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = CardShape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        PinkIconTile(Icons.Outlined.Public, size = 42.dp, iconSize = 21.dp)
                        Text(
                            "上传文件到公共频道",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = onSelectFiles,
                            shape = CapsuleShape,
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            modifier = Modifier.height(38.dp)
                        ) {
                            Icon(Icons.Rounded.Upload, contentDescription = null, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("选择文件", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
            item(key = "public-select-all") {
                SelectAllRow(allSelected) { onSelectAll(it) }
            }
            item(key = "public-batch") {
                BatchBar(
                    count = selected.size,
                    actions = {
                        CapsuleActionButton("批量下载 / 复制", Icons.Rounded.Download, compact = true) {
                            onDownload(items.filter { publicKey(it) in selected })
                        }
                    },
                    onClear = { onSelectAll(false) }
                )
            }
            if (items.isEmpty()) {
                item(key = "public-empty") {
                    EmptyStateCard(
                        title = "公共频道暂时空着",
                        detail = "点击「选择文件」即可公开本机文件；附近设备与浏览器在线共享的文件也会显示在这里。",
                        icon = Icons.Outlined.Public
                    )
                }
            } else {
                items(items, key = ::publicKey) { item ->
                    val key = publicKey(item)
                    val checked = key in selected
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggle(key) },
                        shape = RowShape,
                        colors = CardDefaults.cardColors(
                            containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
                            else MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
                        )
                    ) {
                        Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = checked, onCheckedChange = { onToggle(key) }, modifier = Modifier.size(36.dp))
                            FileTypeIcon(item.file.name, size = 38.dp, iconSize = 19.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    item.file.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${formatFileSize(item.file.sizeBytes)} · ${if (item.isBrowserRelay) "浏览器在线" else if (item.isLocal) "本机" else item.deviceName}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            val downloadable = !item.isLocal || item.isBrowserRelay
                            CapsuleActionButton(
                                text = if (downloadable) "下载" else "链接",
                                icon = if (downloadable) Icons.Rounded.Download else Icons.Outlined.Link,
                                compact = true
                            ) {
                                if (downloadable) onDownload(listOf(item)) else onCopyLink(item.file.fileId)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Remote device files full page (multi-select batch download)
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceFilesPage(
    state: RemoteBrowserState?,
    title: String,
    platform: Platform,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onSelectAll: (Boolean) -> Unit,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onDownload: (NearbyDevice, List<RemoteFileInfo>) -> Unit
) {
    val files = state?.files.orEmpty()
    val allSelected = files.isNotEmpty() && selected.size == files.size
    Column(Modifier.fillMaxSize()) {
        PageHeader(
            title = title,
            subtitle = if (platform == Platform.WINDOWS) "Windows 设备 · 对方发布的文件" else "Android 设备 · 对方发布的文件",
            onBack = onBack,
            actions = {
                CapsuleActionButton("刷新", Icons.Outlined.Refresh, compact = true, onClick = onRefresh)
            }
        )
        when {
            state == null -> EmptyStateCard("设备已离线", "对方设备当前不在附近列表中，可稍后重试。", Icons.Outlined.WifiOff)
            state.loading -> Box(Modifier.fillMaxSize().weight(1f), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            state.error != null -> EmptyStateCard("获取文件失败", state.error, Icons.Outlined.ErrorOutline)
            files.isEmpty() -> EmptyStateCard("对方暂未发布文件", "对方添加文件后，刷新即可查看。", Icons.Outlined.FolderOpen)
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize().weight(1f),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "device-select-all") { SelectAllRow(allSelected) { onSelectAll(it) } }
                item(key = "device-batch") {
                    BatchBar(
                        count = selected.size,
                        actions = {
                            CapsuleActionButton("批量下载", Icons.Rounded.Download, compact = true) {
                                onDownload(state.device, files.filter { it.fileId in selected })
                            }
                        },
                        onClear = { onSelectAll(false) }
                    )
                }
                items(files, key = { it.fileId }) { file ->
                    val checked = file.fileId in selected
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable { onToggle(file.fileId) },
                        shape = RowShape,
                        colors = CardDefaults.cardColors(
                            containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
                            else MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
                        )
                    ) {
                        Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = checked, onCheckedChange = { onToggle(file.fileId) }, modifier = Modifier.size(36.dp))
                            FileTypeIcon(file.name, size = 38.dp, iconSize = 19.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    file.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    if (file.visibility == FileVisibility.PRIVATE) {
                                        "私有 · ${formatFileSize(file.sizeBytes)}"
                                    } else {
                                        formatFileSize(file.sizeBytes)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            CapsuleActionButton(
                                if (file.visibility == FileVisibility.PRIVATE) "申请下载" else "下载",
                                if (file.visibility == FileVisibility.PRIVATE) Icons.Outlined.Lock else Icons.Rounded.Download,
                                compact = true
                            ) {
                                onDownload(state.device, listOf(file))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PageHeader(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    actions: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 20.dp, top = 6.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
        }
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        actions?.invoke()
    }
}

// ---------------------------------------------------------------------------------------------
// Page 2: Nearby devices
// ---------------------------------------------------------------------------------------------

@Composable
private fun NearbyPage(
    nearbyDevices: List<NearbyDevice>,
    status: BackendStatus,
    localNetworkAllowed: Boolean,
    publishedFiles: List<PublishedFile>,
    onViewDevice: (NearbyDevice) -> Unit,
    onSendOffer: (NearbyDevice) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "nearby-header") {
            SectionHeader("附近设备", nearbyDevices.size, modifier = Modifier.padding(top = 4.dp))
        }
        if (nearbyDevices.isEmpty()) {
            item(key = "nearby-empty") {
                EmptyStateCard(
                    title = if (localNetworkAllowed) "正在发现附近设备…" else "需要局域网权限",
                    detail = "请确认对方已打开轻舟并处于同一局域网；状态：${status.message ?: "发现中"}",
                    icon = Icons.Outlined.Devices
                )
            }
        } else {
            items(nearbyDevices, key = { it.id }) { device ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = CardShape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        DeviceAvatar(device.platform, size = 44.dp, iconSize = 22.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                device.name,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${if (device.platform == Platform.WINDOWS) "Windows 电脑" else "Android 设备"} · 在线",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CapsuleActionButton("查看文件", Icons.Outlined.FolderOpen, compact = true) { onViewDevice(device) }
                        CapsuleActionButton(
                            "发送通知",
                            Icons.AutoMirrored.Outlined.Send,
                            enabled = publishedFiles.isNotEmpty(),
                            compact = true
                        ) { onSendOffer(device) }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Page 3: Download history (open file location)
// ---------------------------------------------------------------------------------------------

@Composable
private fun HistoryPage(
    history: List<CompletedDownload>,
    onRefresh: () -> Unit,
    onOpenLocation: (CompletedDownload) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "history-header") {
            SectionHeader("下载历史", history.size, modifier = Modifier.padding(top = 4.dp), action = {
                CapsuleActionButton("刷新", Icons.Outlined.Refresh, compact = true, onClick = onRefresh)
            })
        }
        if (history.isEmpty()) {
            item(key = "history-empty") {
                EmptyStateCard(
                    title = "还没有下载记录",
                    detail = "接收或下载的文件会保存在 Download/轻舟，并出现在这里。",
                    icon = Icons.Outlined.Download
                )
            }
        } else {
            items(history, key = { it.uri.toString() }) { download ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RowShape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
                ) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        FileTypeIcon(download.name, size = 40.dp, iconSize = 20.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                download.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${formatFileSize(download.sizeBytes)} · ${formatTime(download.addedAtEpochMillis)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        CapsuleActionButton("打开位置", Icons.Outlined.FolderOpen, compact = true) {
                            onOpenLocation(download)
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Page 4: Add files (published list moved here, whole panel selects files, batch controls)
// ---------------------------------------------------------------------------------------------

@Composable
private fun PublishPage(
    localNetworkAllowed: Boolean,
    publishedFiles: List<PublishedFile>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onSelectAll: (Boolean) -> Unit,
    onSelectFiles: () -> Unit,
    onRemove: (List<PublishedFile>) -> Unit,
    onSetVisibility: (List<PublishedFile>, Boolean) -> Unit,
    onCopyLink: (String?) -> Unit,
    onSendOffer: (NearbyDevice) -> Unit,
    nearbyDevices: List<NearbyDevice>
) {
    val allSelected = publishedFiles.isNotEmpty() && selected.size == publishedFiles.size
    val selectedFiles = publishedFiles.filter { it.id in selected }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "publish-header") {
            SectionHeader("已发布", publishedFiles.size, modifier = Modifier.padding(top = 4.dp))
        }
        item(key = "publish-drop-card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = localNetworkAllowed, onClick = onSelectFiles),
                shape = CardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f))
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    PinkIconTile(Icons.Rounded.Upload, size = 46.dp, iconSize = 23.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("点击整张卡片选择文件", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "只登记引用，不复制、不移动源文件",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    CapsuleActionButton("选择文件", Icons.Rounded.Add, enabled = localNetworkAllowed, compact = true, onClick = onSelectFiles)
                }
            }
        }
        item(key = "publish-select-all") {
            SelectAllRow(allSelected) { onSelectAll(it) }
        }
        item(key = "publish-batch") {
            BatchBar(
                count = selectedFiles.size,
                actions = {
                    CapsuleActionButton("公开", Icons.Outlined.Public, compact = true) { onSetVisibility(selectedFiles, true) }
                    CapsuleActionButton("设私有", Icons.Outlined.Lock, compact = true) { onSetVisibility(selectedFiles, false) }
                    CapsuleActionButton("移除", Icons.Outlined.Delete, compact = true) { onRemove(selectedFiles) }
                },
                onClear = { onSelectAll(false) }
            )
        }
        if (publishedFiles.isEmpty()) {
            item(key = "publish-empty") {
                EmptyStateCard(
                    title = "还没有发布文件",
                    detail = "点击上方卡片选择文件；已发布文件可发送给附近设备或公开到公共频道。",
                    icon = Icons.Rounded.Upload
                )
            }
        } else {
            items(publishedFiles, key = { it.id }) { file ->
                val checked = file.id in selected
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = localNetworkAllowed, onClick = onSelectFiles),
                    shape = RowShape,
                    colors = CardDefaults.cardColors(
                        containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
                        else MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
                    )
                ) {
                    Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = checked, onCheckedChange = { onToggle(file.id) }, modifier = Modifier.size(36.dp))
                        FileTypeIcon(file.name, size = 38.dp, iconSize = 19.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                file.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${formatFileSize(file.sizeBytes)} · ${if (file.visibility == FileVisibility.PUBLIC) "已公开到公共频道" else "仅本机可见"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Switch(
                            checked = file.visibility == FileVisibility.PUBLIC,
                            onCheckedChange = { makePublic -> onSetVisibility(listOf(file), makePublic) },
                            modifier = Modifier.height(34.dp),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = MaterialTheme.colorScheme.primary
                            )
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(start = 48.dp, end = 8.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (file.visibility == FileVisibility.PUBLIC) {
                            CapsuleActionButton("复制链接", Icons.Outlined.Link, compact = true) { onCopyLink(file.id) }
                        }
                        CapsuleActionButton("移除", Icons.Outlined.Delete, compact = true) { onRemove(listOf(file)) }
                        if (nearbyDevices.isNotEmpty()) {
                            CapsuleActionButton("发送通知", Icons.AutoMirrored.Outlined.Send, compact = true) {
                                onSendOffer(nearbyDevices.first())
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Left settings drawer (appearance + about)
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsDrawer(
    settings: AppSettings,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onPickBackground: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val drawerContext = LocalContext.current
    val drawerShape = RoundedCornerShape(topEnd = 20.dp)
    Surface(
        modifier = modifier.glowBorder(drawerShape),
        color = MaterialTheme.colorScheme.surface,
        shape = drawerShape,
        shadowElevation = 12.dp
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(20.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("设置", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, contentDescription = "关闭设置") }
            }
            Spacer(Modifier.height(18.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                item {
                    Text("外观", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(10.dp))
                    Text("昼夜模式", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppearanceMode.entries.forEach { mode ->
                            val label = when (mode) {
                                AppearanceMode.SYSTEM -> "跟随系统"
                                AppearanceMode.LIGHT -> "浅色"
                                AppearanceMode.DARK -> "深色"
                            }
                            FilledTonalButton(
                                onClick = { onUpdate { it.copy(theme = mode) } },
                                shape = CapsuleShape,
                                contentPadding = PaddingValues(horizontal = 13.dp),
                                modifier = Modifier.height(36.dp)
                            ) {
                                Text(label, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Text("自定义背景", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onPickBackground,
                            shape = CapsuleShape,
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier.height(38.dp)
                        ) { Text("选择背景图片") }
                        OutlinedButton(
                            onClick = { onUpdate { it.copy(backgroundUri = null, backgroundOpacity = 0.35f) } },
                            shape = CapsuleShape,
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier.height(38.dp)
                        ) { Text("恢复默认") }
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("背景透明度", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text(
                            "${(settings.backgroundOpacity * 100).toInt()}%",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Slider(
                        value = settings.backgroundOpacity,
                        onValueChange = { value -> onUpdate { it.copy(backgroundOpacity = value) } },
                        modifier = Modifier.fillMaxWidth().height(28.dp),
                        track = { sliderState ->
                            SliderDefaults.Track(
                                sliderState = sliderState,
                                modifier = Modifier.height(4.dp),
                                colors = SliderDefaults.colors(
                                    activeTrackColor = MaterialTheme.colorScheme.onSurface,
                                    inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant
                                ),
                                drawStopIndicator = null
                            )
                        },
                        thumb = {
                            Box(
                                Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.onSurface)
                            )
                        },
                        colors = SliderDefaults.colors(
                            activeTrackColor = MaterialTheme.colorScheme.onSurface,
                            inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )
                }
                item {
                    Text("局域网共享", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "退到后台或锁屏后，轻舟会保持公共频道在线，同一局域网的设备可通过浏览器访问；切换网络后共享会自动停止，需在公共频道页手动点击「开启共享」。访问地址与「停止共享」在通知栏中。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                item {
                    Spacer(Modifier.height(8.dp))
                    Card(
                        shape = CardShape,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                    ) {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Text("关于", style = MaterialTheme.typography.titleLarge)
                            Spacer(Modifier.height(12.dp))
                            AboutRow("版本号", "V0.1.7")
                            AboutRow("作者", "南黎之风")
                            AboutRow("网址", "https://notos.space") {
                                runCatching {
                                    drawerContext.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse("https://notos.space"))
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AboutRow(label: String, value: String, onClick: (() -> Unit)? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .let { base -> if (onClick != null) base.clickable(onClick = onClick) else base },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            textDecoration = if (onClick != null) androidx.compose.ui.text.style.TextDecoration.Underline else null
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Global dialogs & transfer dock
// ---------------------------------------------------------------------------------------------

@Composable
private fun IncomingDownloadRequestDialog(
    request: IncomingDownloadRequest,
    onApprove: (IncomingDownloadRequest) -> Unit,
    onReject: (IncomingDownloadRequest) -> Unit
) {
    AlertDialog(
        onDismissRequest = { onReject(request) },
        shape = DialogShape,
        icon = { PinkIconTile(Icons.Outlined.Lock, size = 48.dp, iconSize = 24.dp) },
        title = { Text("收到下载申请", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column {
                Text("「${request.requesterDeviceName}」申请下载你的私有文件")
                Spacer(Modifier.height(10.dp))
                Surface(shape = RowShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        FileTypeIcon(request.fileName, size = 36.dp, iconSize = 18.dp)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(request.fileName, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(formatFileSize(request.fileSize), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "只有你点击「同意」后，对方才能下载该文件；下载内容通过加密通道传输。申请有效期约 1 分钟。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(onClick = { onApprove(request) }, shape = CapsuleShape) { Text("同意") }
        },
        dismissButton = {
            OutlinedButton(onClick = { onReject(request) }, shape = CapsuleShape) { Text("拒绝") }
        }
    )
}

@Composable
private fun IncomingOfferDialog(
    offer: IncomingOffer,
    onAccept: (IncomingOffer) -> Unit,
    onReject: (IncomingOffer) -> Unit
) {
    AlertDialog(
        onDismissRequest = { onReject(offer) },
        shape = DialogShape,
        icon = { PinkIconTile(Icons.Rounded.SwapHoriz, size = 48.dp, iconSize = 24.dp) },
        title = { Text("收到接收邀请", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column {
                Text("${offer.sourceDeviceName} 想向你发送文件")
                Spacer(Modifier.height(10.dp))
                Surface(shape = RowShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        FileTypeIcon(offer.fileName, size = 36.dp, iconSize = 18.dp)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(offer.fileName, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(formatFileSize(offer.fileSize), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "无论接收或拒绝，对方都会加入会话列表。点击「接收」后才会开始传输，文件保存到 Download/轻舟。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(onClick = { onAccept(offer) }, shape = CapsuleShape) { Text("接收") }
        },
        dismissButton = {
            OutlinedButton(onClick = { onReject(offer) }, shape = CapsuleShape) { Text("拒绝") }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OfferPickerSheet(
    device: NearbyDevice,
    files: List<PublishedFile>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
    onSend: (List<PublishedFile>) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = SheetShape,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding()) {
            Text("发送接收通知", style = MaterialTheme.typography.titleLarge)
            Text("选择要发送给「${device.name}」的本机文件（可多选）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(files, key = { it.id }) { file ->
                    val checked = file.id in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RowShape)
                            .background(if (checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                            .clickable { onToggle(file.id) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { onToggle(file.id) }, modifier = Modifier.size(36.dp))
                        FileTypeIcon(file.name, size = 34.dp, iconSize = 17.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(formatFileSize(file.sizeBytes), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = onDismiss, shape = CapsuleShape, modifier = Modifier.weight(1f)) { Text("取消") }
                Button(
                    onClick = { onSend(files.filter { it.id in selected }) },
                    enabled = selected.isNotEmpty(),
                    shape = CapsuleShape,
                    modifier = Modifier.weight(1f)
                ) { Text("发送通知") }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun TransferDock(transfers: List<TransferSnapshot>, onCancel: (String) -> Unit) {
    val active = transfers.firstOrNull() ?: return
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        shadowElevation = 6.dp
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (active.direction == TransferDirection.RECEIVE) "正在接收" else "正在发送",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    active.peerDeviceName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { onCancel(active.transferId) }) { Text("取消", style = MaterialTheme.typography.labelMedium) }
            }
            Text(active.fileName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            val total = active.totalBytes
            val progress = if (total != null && total > 0) {
                (active.bytesTransferred.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            } else 0f
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(4.dp))
            Text(
                "${formatBytes(active.bytesTransferred)} / ${formatFileSize(active.totalBytes)}" +
                    if (active.phase == TransferPhase.CONNECTING) " · 连接中" else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
