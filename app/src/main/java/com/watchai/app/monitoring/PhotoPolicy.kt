package com.watchai.app.monitoring

import com.watchai.app.settings.AppSettings
import java.util.Locale

/** Pure policy, shared by every discovery path and covered by unit tests. */
object PhotoPolicy {
    fun accepts(settings: AppSettings, relativePath: String, dateAddedSeconds: Long, generation: Long, baseline: Long, size: Long, pending: Boolean): Boolean {
        if (!settings.enabled || pending || size <= 0 || generation <= baseline) return false
        if (dateAddedSeconds < settings.sessionStartedAt / 1000) return false
        val path = relativePath.replace('\\', '/').trim('/').lowercase(Locale.ROOT) + "/"
        if (path == "pictures/watch ai/" || path.startsWith("pictures/watch ai/")) return false
        if (settings.camera && path == "dcim/camera/") return true
        if (settings.screenshots && (path == "dcim/screenshots/" || path == "pictures/screenshots/")) return true
        return settings.otherFolders.split(';', '\n').map { it.trim().replace('\\', '/').trim('/').lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() && it != "pictures/watch ai" }
            .any { path == "$it/" || path.startsWith("$it/") }
    }
    fun identity(volume: String, version: String, mediaId: Long, generationAdded: Long) = "$volume:$version:$mediaId:$generationAdded"
}
