package com.watchai.app.mode

import android.content.ComponentName
import android.content.Context
import android.provider.MediaStore
import android.service.quicksettings.TileService
import com.watchai.app.AppGraph
import com.watchai.app.database.ModeSession
import com.watchai.app.database.SessionVolume
import com.watchai.app.util.Permissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ModeController(private val context: Context, private val graph: AppGraph) {
    private val transitions = Mutex()
    fun canEnable() = Permissions.hasFullPhotoAccess(context) && runCatching { graph.keys.hasKey() }.getOrDefault(false)

    suspend fun setEnabled(enabled: Boolean): Boolean = withContext(Dispatchers.IO) { transitions.withLock {
        val before = graph.settings.current()
        if (before.enabled == enabled) return@withLock true
        if (enabled) {
            if (!canEnable()) return@withLock false
            val now = System.currentTimeMillis()
            val session = maxOf(now, before.sessionId + 1)
            graph.db.dao().insertSession(ModeSession(session, now))
            for (volume in MediaStore.getExternalVolumeNames(context)) {
                graph.db.dao().insertVolume(SessionVolume(session, volume, MediaStore.getVersion(context, volume),
                    MediaStore.getGeneration(context, volume)))
            }
            graph.settings.update { it.copy(enabled = true, sessionId = session, sessionStartedAt = now) }
            graph.observer.start()
            graph.queue.scheduleDiscovery()
            graph.queue.recover()
            graph.notifications.mode(graph.settings.current().notifications)
            graph.log.event("MODE_ENABLED")
        } else {
            graph.settings.update { it.copy(enabled = false) }
            graph.observer.stop()
            graph.queue.stopDiscovery()
            if (before.cancelRunningOnDisable) graph.queue.cancelProcessing()
            graph.db.dao().pauseAll()
            graph.db.dao().endSession(before.sessionId, System.currentTimeMillis())
            graph.notifications.mode(false)
            graph.log.event("MODE_DISABLED")
        }
        TileService.requestListeningState(context, ComponentName(context, WatchAiTileService::class.java))
        true
    } }
}
