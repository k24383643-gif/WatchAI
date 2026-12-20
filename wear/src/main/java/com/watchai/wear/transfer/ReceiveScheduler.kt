package com.watchai.wear.transfer

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object ReceiveScheduler {
    fun install(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("watch-ai-recovery", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ReceiveWorker>(15, TimeUnit.MINUTES).build())
        enqueue(context)
    }
    fun enqueue(context: Context, waitForPersistence: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<ReceiveWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        val operation = WorkManager.getInstance(context).enqueueUniqueWork("watch-ai-inbox", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        if (waitForPersistence) {
            // Listener owns the callback until WorkManager has persisted its transaction.
            // The journal also survives a callback interruption or enqueue failure.
            try { operation.result.get(10, TimeUnit.SECONDS) } catch (_: Exception) { }
        }
    }
}
