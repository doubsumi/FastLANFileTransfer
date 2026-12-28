package com.fastlan.qingzhou.ui.settings

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AppearanceMode { SYSTEM, LIGHT, DARK }

data class AppSettings(
    val theme: AppearanceMode = AppearanceMode.SYSTEM,
    val backgroundUri: String? = null,
    val backgroundOpacity: Float = 0.35f
)

/** Persists appearance preferences only; never stores transfer or session state. */
class SettingsStore(context: Context) {
    private val prefs = context.getApplicationContext()
        .getSharedPreferences("qingzhou_appearance", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()

    private fun load(): AppSettings {
        val themeName = prefs.getString(KEY_THEME, AppearanceMode.SYSTEM.name)
        val theme = runCatching { AppearanceMode.valueOf(themeName ?: AppearanceMode.SYSTEM.name) }
            .getOrDefault(AppearanceMode.SYSTEM)
        val opacity = prefs.getFloat(KEY_OPACITY, 0.35f).coerceIn(0f, 1f)
        return AppSettings(theme, prefs.getString(KEY_BACKGROUND_URI, null), opacity)
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_state.value)
        _state.value = next
        prefs.edit()
            .putString(KEY_THEME, next.theme.name)
            .putString(KEY_BACKGROUND_URI, next.backgroundUri)
            .putFloat(KEY_OPACITY, next.backgroundOpacity)
            .apply()
    }

    companion object {
        private const val KEY_THEME = "theme"
        private const val KEY_BACKGROUND_URI = "background_uri"
        private const val KEY_OPACITY = "background_opacity"
    }
}
