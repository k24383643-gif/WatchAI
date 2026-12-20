package com.watchai.app.monitoring

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.watchai.app.AppGraph
import com.watchai.app.database.PhotoJob
import com.watchai.app.database.SessionVolume
import com.watchai.app.util.Permissions
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PhotoObserver(private val context: Context, private val graph: AppGraph) {
    private val scanMutex = Mutex()
    private var registered = false
    private var debounce: Job? = null
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) { scheduleScan() }
    }
    @Synchronized fun start() {
        if (registered || !Permissions.hasFullPhotoAccess(context)) return
        context.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
        registered = true
        scheduleScan()
    }
    @Synchronized fun stop() {
        if (registered) context.contentResolver.unregisterContentObserver(observer)
        registered = false
        debounce?.cancel()
    }
    private fun scheduleScan() {
        debounce?.cancel()
        debounce = graph.scope.launch {
            delay(1200)
            runCatching { scan() }.onFailure { graph.log.event("OBSERVER_SCAN_FAILED") }
        }
    }
    suspend fun awaitIdle() { scanMutex.withLock { } }
    suspend fun scan() = withContext(Dispatchers.IO) { scanMutex.withLock {
        val settings = graph.settings.current()
        if (!settings.enabled || !Permissions.hasFullPhotoAccess(context)) return@withLock
        val baselines = graph.db.dao().volumes(settings.sessionId).associateBy { it.volume }
        for (volume in MediaStore.getExternalVolumeNames(context)) {
            ensureActive()
            val version = MediaStore.getVersion(context, volume)
            val baseline = baselines[volume]
            if (baseline == null || baseline.version != version) {
                // A newly mounted/rebuilt library has no reliable activation baseline. Do not upload old files.
                graph.db.dao().insertVolume(SessionVolume(settings.sessionId, volume, version, MediaStore.getGeneration(context, volume)))
                graph.log.event("MEDIA_VOLUME_BASELINE_RESET")
                continue
            }
            val collection = MediaStore.Images.Media.getContentUri(volume)
            val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.SIZE,
                MediaStore.Images.Media.GENERATION_ADDED, MediaStore.Images.Media.IS_PENDING)
            context.contentResolver.query(collection, projection,
                "${MediaStore.Images.Media.GENERATION_ADDED}>? AND ${MediaStore.Images.Media.DATE_ADDED}>=? AND ${MediaStore.Images.Media.IS_PENDING}=0",
                arrayOf(baseline.baselineGeneration.toString(), (settings.sessionStartedAt / 1000).toString()),
                "${MediaStore.Images.Media.DATE_ADDED} ASC, ${MediaStore.Images.Media._ID} ASC")?.use { cursor ->
                while (cursor.moveToNext()) {
                    ensureActive()
                    // Recheck mode for every insertion; a late observer callback cannot re-enable uploads.
                    val latest = graph.settings.current()
                    if (!latest.enabled || latest.sessionId != settings.sessionId) break
                    val id = cursor.getLong(0)
                    val size = cursor.getLong(5)
                    val generation = cursor.getLong(6)
                    if (!PhotoPolicy.accepts(latest, cursor.getString(2) ?: "", cursor.getLong(3), generation,
                            baseline.baselineGeneration, size, cursor.getInt(7) != 0)) continue
                    val uri = ContentUris.withAppendedId(collection, id)
                    val now = System.currentTimeMillis()
                    val jobId = graph.db.dao().insertJob(PhotoJob(uri = uri.toString(), createdAt = now,
                        sessionId = settings.sessionId, displayName = cursor.getString(1) ?: "Фото $id",
                        identity = PhotoPolicy.identity(volume, version, id, generation), mediaId = id, volume = volume,
                        capturedAt = cursor.getLong(4).takeIf { it > 0 } ?: cursor.getLong(3) * 1000, size = size))
                    if (jobId > 0) { graph.log.event("PHOTO_DISCOVERED", jobId); graph.queue.enqueue(jobId) }
                }
            }
        }
        graph.queue.recover()
    } }
}
