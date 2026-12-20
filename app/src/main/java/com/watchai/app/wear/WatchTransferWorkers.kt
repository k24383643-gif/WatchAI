package com.watchai.app.wear

import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.watchai.app.graph
import kotlinx.coroutines.CancellationException

class WatchPublishWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getLong(WatchSyncCoordinator.JOB_ID, -1)
        if (id < 1) return Result.failure()
        return if (applicationContext.graph.watchSync.publish(id)) Result.success() else Result.retry()
    }
}

class WatchAckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val value = inputData.getString(WatchSyncCoordinator.ACK_URI) ?: return Result.failure()
        return try {
            applicationContext.graph.watchSync.acceptAcknowledgement(Uri.parse(value))
            Result.success()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (runAttemptCount < 4) Result.retry() else Result.failure() }
    }
}

class WatchRecoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        applicationContext.graph.watchSync.recover()
        return Result.success()
    }
}
