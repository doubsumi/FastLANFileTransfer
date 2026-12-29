package com.fastlan.qingzhou.platform

import android.content.Context

/**
 * Persists whether LAN sharing was stopped explicitly (network change or "停止共享") and must wait
 * for a manual start. Stored in a tiny private preference file; never holds transfer state.
 */
object ShareControl {
    private const val PREFS = "qingzhou_share_control"
    private const val KEY_MANUAL_START_REQUIRED = "manual_start_required"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun requiresManualStart(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MANUAL_START_REQUIRED, false)

    fun setRequiresManualStart(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_MANUAL_START_REQUIRED, value).apply()
    }
}
