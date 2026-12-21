package com.screenar.app.auto

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

/**
 * Wave B4: Quick Settings tile «АВТО-AR» — 1 tap in the Android shade arms/disarms the auto service.
 * If Android refuses a foreground-service start from the tile, opens ScreenAR (which arms it).
 */
class ScreenArTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        if (AutoArRuntime.isArmed(this)) {
            ScreenArAutoService.stop(this)
        } else {
            try {
                ScreenArAutoService.start(this)
            } catch (e: Exception) {
                Log.w("ScreenAR-Tile", "FGS start refused from tile, opening app", e)
                AutoArRuntime.setArmed(this, false)
                openAppToArm()
            }
        }
        refresh()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openAppToArm() {
        val intent = ScreenArAutoService.mainIntent(this, LaunchMode.STANDARD_PREVIEW)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_ARM_FROM_TILE, true)
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(this, 20, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val armed = AutoArRuntime.isArmed(this)
        tile.state = if (armed) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "АВТО-AR"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (armed) "Увімкнено" else "Вимкнено"
        }
        tile.updateTile()
    }

    companion object {
        const val EXTRA_ARM_FROM_TILE = "com.screenar.app.extra.ARM_FROM_TILE"
    }
}
