package com.watchai.app

import android.app.Application
import android.content.Context
import com.watchai.app.database.WatchDatabase
import com.watchai.app.gemini.GeminiClient
import com.watchai.app.gemini.StoryGenerator
import com.watchai.app.mode.ModeController
import com.watchai.app.monitoring.PhotoObserver
import com.watchai.app.security.ApiKeyStore
import com.watchai.app.settings.SettingsStore
import com.watchai.app.storage.ImageSaver
import com.watchai.app.util.LocalLog
import com.watchai.app.util.Notifications
import com.watchai.app.util.Permissions
import com.watchai.app.workers.QueueCoordinator
import com.watchai.app.wear.WatchStorySync
import com.watchai.app.wear.WatchSyncCoordinator
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

val Context.graph: AppGraph get() = (applicationContext as WatchAiApplication).graph

class WatchAiApplication : Application() {
    lateinit var graph: AppGraph
        private set
    override fun onCreate() { super.onCreate(); graph = AppGraph(this); graph.start() }
}

class AppGraph(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> log.event("BACKGROUND_TASK_FAILED") })
    val settings = SettingsStore(context)
    val keys = ApiKeyStore(context)
    val db = WatchDatabase.create(context)
    val gemini = GeminiClient()
    internal val stories = StoryGenerator(context, settings, keys, gemini)
    val saver = ImageSaver(context)
    val log = LocalLog(context)
    val notifications = Notifications(context)
    val queue = QueueCoordinator(context, this)
    val observer = PhotoObserver(context, this)
    val mode = ModeController(context, this)
    val watchSync = WatchSyncCoordinator(context, this)
    internal val watchStories = WatchStorySync(context, stories)
    fun start() {
        watchSync.start()
        watchStories.start()
        scope.launch {
            db.dao().interruptOldDemos()
            var lastNetwork: Boolean? = null
            settings.flow.map { Triple(it.enabled, it.mobileData, it.notifications) }.distinctUntilChanged().collect { (enabled, mobile, notify) ->
                if (enabled && Permissions.hasFullPhotoAccess(context)) {
                    observer.start()
                    queue.scheduleDiscovery()
                    if (lastNetwork != null && lastNetwork != mobile) queue.refreshNetworkConstraints() else queue.recover()
                    notifications.mode(notify)
                } else {
                    observer.stop()
                    queue.stopDiscovery()
                    notifications.mode(false)
                    if (enabled) mode.setEnabled(false)
                }
                lastNetwork = mobile
            }
        }
    }
}
