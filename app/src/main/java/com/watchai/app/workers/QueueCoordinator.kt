package com.watchai.app.workers

import android.content.Context
import android.provider.MediaStore
import androidx.room.withTransaction
import androidx.work.*
import com.watchai.app.AppGraph
import com.watchai.app.database.*
import com.watchai.app.gemini.AnalysisResult
import com.watchai.app.gemini.GeminiResponseParser
import com.watchai.app.renderer.WatchCardRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.UUID

class QueueCoordinator(private val context: Context, private val graph: AppGraph) {
    private val wm get() = WorkManager.getInstance(context)
    val processingGate = Mutex()
    private val enqueueGate = Mutex()
    private val reprocessGate = Mutex()

    suspend fun enqueue(id: Long) = withContext(Dispatchers.IO) { enqueueGate.withLock {
        val settings = graph.settings.current()
        val job = graph.db.dao().getJob(id) ?: return@withLock
        if (job.answerOrigin == AnswerOrigin.MANUAL) {
            if (!job.hidden && job.status in setOf(JobStatus.QUEUED, JobStatus.PAUSED, JobStatus.RENDERING)) {
                wm.enqueueUniqueWork("edit-$id-r${job.workRevision}", ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<EditedAnswerWorker>().setInputData(workDataOf("job_id" to id))
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).addTag(LOCAL_EDIT_TAG).build())
            }
            return@withLock
        }
        if (!settings.enabled || job.hidden || job.status in setOf(JobStatus.DONE, JobStatus.SKIPPED, JobStatus.ERROR)) return@withLock
        val constraints = Constraints.Builder().setRequiredNetworkType(if (settings.mobileData) NetworkType.CONNECTED else NetworkType.UNMETERED).build()
        val builder = OneTimeWorkRequestBuilder<PhotoProcessingWorker>()
            .setInputData(workDataOf("job_id" to id)).setConstraints(constraints)
            .setInitialDelay((job.nextAttemptAt - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(PROCESSING_TAG)
        val name = "photo-$id-r${job.workRevision}"
        val existing = wm.getWorkInfosForUniqueWork(name).get().firstOrNull { !it.state.isFinished }
        if (existing != null) {
            if (existing.constraints.requiredNetworkType != constraints.requiredNetworkType) {
                val result = wm.updateWork(builder.setId(existing.id).build()).get()
                if (result == WorkManager.UpdateResult.NOT_APPLIED)
                    wm.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, builder.build())
            }
        } else wm.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, builder.build())
        Unit
    } }
    suspend fun recover() {
        recoverEditedAnswers()
        if (!graph.settings.current().enabled) return
        graph.db.dao().unfinished().forEach { enqueue(it.id) }
    }
    suspend fun recoverEditedAnswers() { graph.db.dao().unfinishedEdits().forEach { enqueue(it.id) } }
    fun scheduleDiscovery() {
        wm.enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<DiscoveryWorker>(15, TimeUnit.MINUTES).addTag(DISCOVERY_TAG).build())
        armContentTrigger(ExistingWorkPolicy.KEEP)
    }
    fun armContentTrigger(policy: ExistingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE) {
        val constraints = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(2, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(15, TimeUnit.SECONDS).build()
        wm.enqueueUniqueWork(CONTENT_NAME, policy,
            OneTimeWorkRequestBuilder<DiscoveryWorker>().setConstraints(constraints)
                .setInputData(workDataOf("content_trigger" to true)).addTag(DISCOVERY_TAG).build())
    }
    fun stopDiscovery() { wm.cancelAllWorkByTag(DISCOVERY_TAG) }
    suspend fun cancelProcessing() = withContext(Dispatchers.IO) { wm.cancelAllWorkByTag(PROCESSING_TAG).result.get(); Unit }
    suspend fun refreshNetworkConstraints() {
        cancelProcessing()
        recover()
    }
    suspend fun retry(id: Long) = withContext(Dispatchers.IO) {
        val job = graph.db.dao().getJob(id) ?: return@withContext
        if (job.answerOrigin != AnswerOrigin.MANUAL && !graph.settings.current().enabled)
            throw IllegalStateException("Сначала включите Watch AI: очередь при выключенном режиме приостановлена")
        if (job.hidden || job.status !in setOf(JobStatus.ERROR, JobStatus.PAUSED)) return@withContext
        graph.db.dao().updateJob(job.copy(status = JobStatus.QUEUED, attempts = 0, error = null,
            workRevision = job.workRevision + 1, nextAttemptAt = 0, updatedAt = System.currentTimeMillis()))
        enqueue(id)
    }
    /** Explicit user action: a fresh photo analysis, never a reuse of the previous JSON or PNGs. */
    suspend fun reprocess(id: Long): Long = withContext(Dispatchers.IO) { reprocessGate.withLock {
        val settings = graph.settings.current()
        check(settings.enabled) { "Сначала включите Watch AI: повторное решение отправляет фотографию в Gemini" }
        val freshId = graph.db.withTransaction {
            val original = requireNotNull(graph.db.dao().getJob(id)) { "Исходное задание отсутствует" }
            check(!original.hidden && original.status in setOf(JobStatus.DONE, JobStatus.SKIPPED) &&
                original.volume != "local" && original.uri.isNotBlank()) { "Повторное решение недоступно для этого задания" }
            val pending = graph.db.dao().pendingReplacement(id)
            check(pending?.answerOrigin != AnswerOrigin.MANUAL) { "Ручное исправление этого снимка уже сохраняется. Дождитесь его завершения." }
            pending?.id ?: run {
                val now = System.currentTimeMillis()
                graph.db.dao().insertJob(original.copy(id = 0, identity = "manual:$id:${UUID.randomUUID()}",
                    status = JobStatus.QUEUED, createdAt = now, updatedAt = now, sessionId = settings.sessionId,
                    error = null, resultJson = null, attempts = 0, workRevision = 0, hidden = false,
                    nextAttemptAt = 0, replacesJobId = id, answerOrigin = AnswerOrigin.GEMINI)).also { check(it > 0) }
            }
        }
        enqueue(freshId)
        graph.log.event("REPROCESS_QUEUED", freshId)
        freshId
    } }
    /** Explicit local edit. The original photograph is neither read nor sent to any model. */
    suspend fun saveEditedAnswer(id: Long, result: AnalysisResult): Long = withContext(Dispatchers.IO) { reprocessGate.withLock {
        val encoded = GeminiResponseParser.json.encodeToString(AnalysisResult.serializer(), result)
        val validated = GeminiResponseParser.parse(encoded)
        require(validated.hasTasks && validated.cards.isNotEmpty()) { "Добавьте непустые ответы на задания" }
        val freshId = graph.db.withTransaction {
            val original = requireNotNull(graph.db.dao().getJob(id)) { "Исходное задание отсутствует" }
            check(!original.hidden && original.status == JobStatus.DONE && original.volume != "local" && original.uri.isNotBlank()) {
                "Исправление доступно для готового задания с исходной фотографией"
            }
            val pending = graph.db.dao().pendingReplacement(id)
            if (pending != null) {
                check(pending.answerOrigin == AnswerOrigin.MANUAL && pending.resultJson == encoded) {
                    "Другое новое решение этого снимка уже обрабатывается. Дождитесь завершения."
                }
                pending.id
            } else {
                val now = System.currentTimeMillis()
                graph.db.dao().insertJob(original.copy(id = 0, identity = "edit:$id:${UUID.randomUUID()}",
                    status = JobStatus.QUEUED, createdAt = now, updatedAt = now, error = null,
                    resultJson = encoded, attempts = 0, workRevision = 0, hidden = false, nextAttemptAt = 0,
                    replacesJobId = id, answerOrigin = AnswerOrigin.MANUAL)).also { check(it > 0) }
            }
        }
        enqueue(freshId)
        graph.log.event("EDITED_ANSWER_QUEUED", freshId)
        freshId
    } }
    suspend fun createDemo(): List<String> = withContext(Dispatchers.IO) { processingGate.withLock {
        val now = System.currentTimeMillis()
        val id = graph.db.dao().insertJob(PhotoJob(uri = "", createdAt = now, sessionId = 0, displayName = "Локальный пример",
            identity = "demo:$now", mediaId = 0, volume = "local", capturedAt = now, size = 0, status = JobStatus.RENDERING))
        try {
            val pages = withContext(Dispatchers.Default) { WatchCardRenderer().renderDemo() }
            try {
                pages.mapIndexed { index, page ->
                    val name = "WA_DEMO_${now}_C${(index + 1).toString().padStart(3, '0')}.png"
                    val uri = graph.saver.save(page.bitmap, name, now + 1000 - index).toString()
                    graph.db.dao().insertOutput(OutputCard(jobId = id, ordinal = index + 1, questionNumber = page.questionNumber,
                        questionPage = page.questionPage, title = page.title, uri = uri, displayName = name))
                    uri
                }.also { graph.watchSync.completeJob(id) }
            } finally { pages.forEach { it.bitmap.recycle() } }
        } catch (e: Exception) {
            graph.db.dao().setStatus(id, JobStatus.ERROR, "Не удалось создать пример: проверьте свободное место")
            throw e
        }
    } }
    suspend fun clearHistory(deleteOutputs: Boolean) = withContext(Dispatchers.IO) {
        // Disable first: neither the observer nor a recovery scan can insert jobs during deletion.
        graph.mode.setEnabled(false)
        graph.observer.awaitIdle()
        cancelProcessing()
        wm.cancelAllWorkByTag(LOCAL_EDIT_TAG).result.get()
        processingGate.withLock {
            graph.watchSync.clearTransfers()
            if (deleteOutputs) {
                graph.db.dao().allOutputs().forEach { graph.saver.delete(it.uri) }
            }
            graph.db.withTransaction { graph.db.dao().clearOutputs(); graph.db.dao().hideHistory() }
            graph.log.clear()
        }
    }
    companion object {
        const val PROCESSING_TAG = "watch-ai-processing"
        const val LOCAL_EDIT_TAG = "watch-ai-local-edits"
        const val DISCOVERY_TAG = "watch-ai-discovery"
        const val PERIODIC_NAME = "watch-ai-recovery"
        const val CONTENT_NAME = "watch-ai-media-events"
    }
}
