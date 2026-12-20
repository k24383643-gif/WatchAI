package com.watchai.app.mode

import android.app.PendingIntent
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.watchai.app.MainActivity
import com.watchai.app.graph
import kotlinx.coroutines.*

class WatchAiTileService : TileService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    override fun onStartListening() {
        super.onStartListening()
        serviceScope.launch { updateTile(graph.settings.current().enabled) }
    }
    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }
    private fun toggle() {
        serviceScope.launch {
            try {
                val enabled = graph.settings.current().enabled
                if (!enabled && !graph.mode.canEnable()) { openSetup(); return@launch }
                val success = graph.mode.setEnabled(!enabled)
                if (!success) openSetup()
                updateTile(graph.settings.current().enabled)
            } catch (_: Exception) {
                graph.log.event("TILE_TOGGLE_FAILED")
                openSetup()
            }
        }
    }
    private fun updateTile(enabled: Boolean) {
        qsTile?.apply { state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "Watch AI"; subtitle = if (enabled) "Включён" else "Выключен"; updateTile() }
    }
    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated") // Intent overload is required only on Android 13; PendingIntent starts at API 34.
    private fun openSetup() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        else startActivityAndCollapse(intent)
    }
    override fun onDestroy() { serviceScope.cancel(); super.onDestroy() }
}
