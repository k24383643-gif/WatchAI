package com.watchai.app.workers

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.watchai.app.graph
import kotlinx.coroutines.CancellationException

class DiscoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = applicationContext.graph
        if (!graph.settings.current().enabled) return Result.success()
        return try {
            // Register the successor before scanning. A full active-session query closes the re-arm gap.
            if (inputData.getBoolean("content_trigger", false)) graph.queue.armContentTrigger()
            graph.observer.scan()
            Result.success()
        } catch (e: CancellationException) { throw e
        } catch (_: SecurityException) {
            graph.log.event("PHOTO_PERMISSION_REVOKED")
            graph.mode.setEnabled(false)
            Result.success()
        } catch (_: Exception) {
            graph.log.event("DISCOVERY_FAILED", attempt = runAttemptCount)
            // Content children depend on this node succeeding. The periodic recovery remains a second path.
            if (inputData.getBoolean("content_trigger", false)) Result.success()
            else if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}
