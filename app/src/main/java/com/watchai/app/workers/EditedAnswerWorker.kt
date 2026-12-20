package com.watchai.app.workers

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.watchai.app.database.AnswerOrigin
import com.watchai.app.database.JobStatus
import com.watchai.app.gemini.GeminiResponseParser
import com.watchai.app.graph
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Durable local rendering of explicitly edited text. It cannot call Gemini or read the source photo. */
class EditedAnswerWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val graph = applicationContext.graph
        val id = inputData.getLong("job_id", -1)
        if (id <= 0) return@withContext Result.failure()
        graph.queue.processingGate.withLock {
            val job = graph.db.dao().getJob(id) ?: return@withLock Result.success()
            if (job.hidden || job.answerOrigin != AnswerOrigin.MANUAL || job.status in setOf(JobStatus.DONE, JobStatus.SKIPPED, JobStatus.ERROR))
                return@withLock Result.success()
            try {
                val result = GeminiResponseParser.parse(requireNotNull(job.resultJson))
                require(result.hasTasks && result.cards.isNotEmpty())
                graph.db.dao().setStatus(id, JobStatus.RENDERING)
                val total = writeAnswerCards(graph, job, result)
                ensureActive()
                graph.watchSync.completeJob(id, expectedCards = total)
                graph.log.event("EDITED_ANSWER_COMPLETE", id)
                if (graph.settings.current().notifications) graph.notifications.completed(id, total)
                Result.success()
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    val current = graph.db.dao().getJob(id)
                    if (current != null && !current.hidden && current.status != JobStatus.DONE)
                        graph.db.dao().setStatus(id, JobStatus.PAUSED)
                }
                throw e
            } catch (_: IOException) {
                val retry = runAttemptCount < 3
                graph.db.dao().setStatus(id, if (retry) JobStatus.QUEUED else JobStatus.ERROR,
                    "Не удалось сохранить исправленные PNG. Проверьте свободное место и повторите.")
                if (retry) Result.retry() else Result.failure()
            } catch (error: Exception) {
                graph.db.dao().setStatus(id, JobStatus.ERROR,
                    error.message ?: "Не удалось создать карточки из исправленного ответа")
                Result.failure()
            }
        }
    }
}
