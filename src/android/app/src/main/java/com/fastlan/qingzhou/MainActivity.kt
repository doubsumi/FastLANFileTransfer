package com.fastlan.qingzhou

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.platform.QingzhouShareService
import com.fastlan.qingzhou.ui.MainViewModel
import com.fastlan.qingzhou.ui.QingzhouApp
import com.fastlan.qingzhou.ui.settings.AppearanceMode
import com.fastlan.qingzhou.ui.theme.QingzhouTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private var localNetworkAllowed by mutableStateOf(true)
    private var isForeground = false
    private var pendingVisibility = FileVisibility.PRIVATE
    private var notificationPermissionAsked = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        localNetworkAllowed = granted || !requiresLocalNetworkPermission()
        if (localNetworkAllowed && isForeground) {
            startSharing()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Optional: sharing keeps running even if the notification is hidden. */ }

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.publish(uris, pendingVisibility)
    }

    private val backgroundPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        viewModel.settingsStore.update { it.copy(backgroundUri = uri.toString()) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Draw content behind the system bars, but keep the bars themselves transparent so the
        // system status bar is never rendered twice or wrapped in an extra contrast scrim.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        localNetworkAllowed = checkLocalNetworkPermission()
        if (!localNetworkAllowed) {
            requestLocalNetworkPermission()
        }
        setContent {
            val settings by viewModel.settingsStore.state.collectAsStateWithLifecycle()
            val darkTheme = when (settings.theme) {
                AppearanceMode.SYSTEM -> isSystemInDarkTheme()
                AppearanceMode.LIGHT -> false
                AppearanceMode.DARK -> true
            }
            LaunchedEffect(darkTheme) {
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
            QingzhouTheme(darkTheme = darkTheme, backgroundOpacity = settings.backgroundOpacity) {
                QingzhouApp(
                    viewModel = viewModel,
                    localNetworkAllowed = localNetworkAllowed,
                    onRequestPermission = { requestLocalNetworkPermission() },
                    onSelectFiles = { visibility ->
                        pendingVisibility = visibility
                        filePicker.launch(arrayOf("*/*"))
                    },
                    onPickBackground = { backgroundPicker.launch(arrayOf("image/*")) }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        isForeground = true
        localNetworkAllowed = checkLocalNetworkPermission()
        if (localNetworkAllowed) {
            // The foreground service owns the LAN server lifecycle so the public channel stays
            // reachable from browsers while the app is backgrounded or the screen is locked.
            startSharing()
        }
    }

    override fun onStop() {
        isForeground = false
        super.onStop()
    }

    private fun startSharing() {
        val started = QingzhouShareService.startIfAllowed(this)
        if (started) requestNotificationPermissionIfNeeded()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (notificationPermissionAsked) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        notificationPermissionAsked = true
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun requiresLocalNetworkPermission(): Boolean = Build.VERSION.SDK_INT >= 37

    private fun checkLocalNetworkPermission(): Boolean {
        if (!requiresLocalNetworkPermission()) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestLocalNetworkPermission() {
        if (requiresLocalNetworkPermission()) {
            permissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else {
            localNetworkAllowed = true
        }
    }
}
