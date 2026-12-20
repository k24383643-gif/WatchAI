package com.watchai.app.wear

import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.WearableListenerService
import com.watchai.app.graph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

class WatchStoryListenerService : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        events.forEach { event ->
            if (event.type != DataEvent.TYPE_CHANGED) return@forEach
            val item = event.dataItem
            val request = WatchStorySync.readRequest(item) ?: return@forEach
            WatchStorySync.enqueue(this, item.uri, request, waitForPersistence = true)
        }
    }
}

class WatchStoryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val uri = inputData.getString(WatchStorySync.REQUEST_URI)?.let(Uri::parse) ?: return Result.failure()
        val id = inputData.getString(WatchStorySync.REQUEST_ID) ?: return Result.failure()
        return try {
            applicationContext.graph.watchStories.process(uri, id)
            Result.success()
        } catch (_: TimeoutCancellationException) {
            syncRetry(runAttemptCount)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            syncRetry(runAttemptCount)
        }
    }
}

class WatchStoryRecoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        applicationContext.graph.watchStories.recover()
        Result.success()
    } catch (_: TimeoutCancellationException) {
        syncRetry(runAttemptCount)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        syncRetry(runAttemptCount)
    }
}

private fun syncRetry(attempt: Int): androidx.work.ListenableWorker.Result =
    if (attempt < 4) androidx.work.ListenableWorker.Result.retry() else androidx.work.ListenableWorker.Result.failure()
