package com.screenar.app.auto

import android.content.Context

/**
 * Process-wide glue between MainActivity, ScreenArAutoService and ScreenArTileService.
 * `ownCameraActive` lets the service ignore camera events caused by ScreenAR itself.
 */
object AutoArRuntime {
    const val PREFS = "screenar"
    const val PREF_AUTO_AR = "auto_ar"

    @Volatile
    var ownCameraActive: Boolean = false
        private set

    @Volatile
    var listener: ((ownActive: Boolean) -> Unit)? = null

    /** Wall-clock ms when ownCameraActive last went true -> false, or -1. */
    @Volatile
    var ownCameraReleasedAtMs: Long = -1L
        private set

    fun setOwnCameraActive(active: Boolean) {
        if (ownCameraActive && !active) ownCameraReleasedAtMs = System.currentTimeMillis()
        ownCameraActive = active
        listener?.invoke(active)
    }

    fun isArmed(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_AUTO_AR, false)

    fun setArmed(ctx: Context, armed: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_AUTO_AR, armed).apply()
    }
}
