package com.fastlan.qingzhou.platform

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.fastlan.qingzhou.MainActivity
import com.fastlan.qingzhou.R
import com.fastlan.qingzhou.backend.model.BackendStatus
import com.fastlan.qingzhou.backend.model.ServiceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Foreground service that keeps the in-process LAN backend alive after the app leaves the
 * foreground, so browsers on other LAN devices can keep opening this phone's public-channel page.
 *
 * The low-importance notification shows the current browser URL and provides a "停止共享" action.
 * Network changes (Wi-Fi switch, hotspot toggling) debounce into a rebind that reuses the sticky
 * HTTP port and re-announces presence. The service never persists anything on disk.
 */
class QingzhouShareService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val backend: QingzhouBackend get() = QingzhouBackend.getInstance(applicationContext)

    private var active = false
    private var statusJob: Job? = null
    private var restartJob: Job? = null
    private var connectivity: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var callbacksReadyAtMillis = 0L
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ShareControl.setRequiresManualStart(this, true)
            cancelStoppedNotification()
            if (active) {
                stopSharing()
            } else {
                scope.launch {
                    runCatching { backend.stopToBackground() }
                    stopSelf()
                }
            }
            return START_NOT_STICKY
        }
        ShareControl.setRequiresManualStart(this, false)
        cancelStoppedNotification()
        stopping = false
        if (!active) {
            active = true
            startForegroundCompat(buildNotification(backend.status.value))
            statusJob?.cancel()
            statusJob = scope.launch {
                backend.status.collect { updateNotification(it) }
            }
        }
        // Idempotent: also retries after UNAVAILABLE (no LAN) or a manual restart request.
        scope.launch { backend.startForeground() }
        return START_STICKY
    }

    override fun onDestroy() {
        active = false
        statusJob?.cancel()
        restartJob?.cancel()
        unregisterNetworkCallback()
        runBlocking {
            withTimeoutOrNull(2_500L) {
                withContext(Dispatchers.IO) { backend.stopToBackground() }
            }
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun stopSharing() {
        ShareControl.setRequiresManualStart(this, true)
        if (!active) {
            stopSelf()
            return
        }
        active = false
        stopping = true
        statusJob?.cancel()
        restartJob?.cancel()
        scope.launch {
            runCatching { backend.stopToBackground() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "局域网浏览器共享",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持公共频道可被同一局域网的浏览器访问"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(status: BackendStatus) {
        if (!active) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(status)) }
    }

    private fun buildNotification(status: BackendStatus): Notification {
        val url = backend.browserUrl()
        val title: String
        val text: String
        when {
            status.state == ServiceState.ONLINE && url != null -> {
                title = "轻舟 · 浏览器共享中"
                text = "浏览器访问：$url"
            }
            status.state == ServiceState.STARTING -> {
                title = "轻舟 · 正在启动共享"
                text = "正在启用局域网共享…"
            }
            status.state == ServiceState.UNAVAILABLE -> {
                title = "轻舟 · 共享暂不可用"
                text = status.message ?: "请确认已连接 Wi-Fi 或局域网"
            }
            else -> {
                title = "轻舟 · 等待网络"
                text = "正在等待局域网连接…"
            }
        }
        val detail = if (url != null && status.state == ServiceState.ONLINE) {
            "附近设备可在浏览器打开此地址，浏览、下载或上传公共频道文件。\n$url"
        } else {
            "同一局域网的设备可通过浏览器访问本机公共频道。"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent())
            .addAction(0, "停止共享", stopIntent())
            .build()
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stopIntent(): PendingIntent {
        val intent = Intent(this, QingzhouShareService::class.java).setAction(ACTION_STOP)
        return PendingIntent.getService(
            this,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivity = cm
        // Ignore the immediate callbacks fired for already-connected networks on registration.
        callbacksReadyAtMillis = SystemClock.elapsedRealtime() + 1_500L
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleRebind()
            override fun onLost(network: Network) = scheduleRebind()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleRebind()
        }
        networkCallback = callback
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        runCatching { cm.registerNetworkCallback(request, callback) }
    }

    private fun unregisterNetworkCallback() {
        val cm = connectivity
        val callback = networkCallback
        connectivity = null
        networkCallback = null
        if (cm != null && callback != null) runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun scheduleRebind() {
        scope.launch {
            if (!active || stopping) return@launch
            if (SystemClock.elapsedRealtime() < callbacksReadyAtMillis) return@launch
            restartJob?.cancel()
            restartJob = launch {
                delay(900L)
                if (!active || stopping) return@launch
                // A network switch must never silently keep (or re-open) sharing on a new network:
                // stop completely and wait for the user to tap "开启共享" again.
                stopForNetworkChange()
            }
        }
    }

    private fun stopForNetworkChange() {
        if (!active || stopping) return
        stopping = true
        active = false
        ShareControl.setRequiresManualStart(this, true)
        statusJob?.cancel()
        restartJob?.cancel()
        scope.launch {
            runCatching { backend.stopToBackground() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            postStoppedNotification()
            stopSelf()
        }
    }

    private fun postStoppedNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle("轻舟 · 浏览器共享已停止")
            .setContentText("网络已变化，点击打开轻舟并手动开启共享")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppIntent())
            .build()
        runCatching { manager.notify(NOTIFICATION_STOPPED_ID, notification) }
    }

    private fun cancelStoppedNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { manager.cancel(NOTIFICATION_STOPPED_ID) }
    }

    companion object {
        private const val CHANNEL_ID = "qingzhou_share"
        private const val NOTIFICATION_ID = 45871
        private const val NOTIFICATION_STOPPED_ID = 45872
        private const val ACTION_START = "com.fastlan.qingzhou.action.START_SHARE"
        private const val ACTION_STOP = "com.fastlan.qingzhou.action.STOP_SHARE"

        /**
         * Starts sharing automatically when the app is opened, unless the user (or a network
         * change) stopped it — in that case it stays off until [startManually] is called.
         */
        fun startIfAllowed(context: Context): Boolean {
            val appContext = context.applicationContext
            if (ShareControl.requiresManualStart(appContext)) return false
            startService(appContext)
            return true
        }

        /** User explicitly tapped "开启共享"/"重试": clear the stopped flag and start. */
        fun startManually(context: Context) {
            val appContext = context.applicationContext
            ShareControl.setRequiresManualStart(appContext, false)
            cancelStoppedNotification(appContext)
            startService(appContext)
        }

        private fun startService(appContext: Context) {
            val intent = Intent(appContext, QingzhouShareService::class.java).setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(appContext, intent) }
        }

        /** User stopped sharing in-app or from the notification action. */
        fun stop(context: Context) {
            val appContext = context.applicationContext
            ShareControl.setRequiresManualStart(appContext, true)
            runCatching {
                appContext.startService(
                    Intent(appContext, QingzhouShareService::class.java).setAction(ACTION_STOP)
                )
            }
        }

        private fun cancelStoppedNotification(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            runCatching { manager.cancel(NOTIFICATION_STOPPED_ID) }
        }
    }
}
