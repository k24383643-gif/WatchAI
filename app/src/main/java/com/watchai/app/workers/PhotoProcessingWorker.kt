package com.watchai.app.workers

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.MediaStore
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.watchai.app.database.*
import com.watchai.app.gemini.*
import com.watchai.app.graph
import com.watchai.app.renderer.CardLayoutException
import com.watchai.app.util.ImagePreparer
import com.watchai.app.util.Permissions
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import java.io.IOException

class PhotoProcessingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val graph get() = applicationContext.graph
    override suspend fun doWork(): Result {
        val id = inputData.getLong("job_id", -1)
        if (id <= 0) return Result.failure()
        return graph.queue.processingGate.withLock {
            val job = graph.db.dao().getJob(id) ?: return@withLock Result.success()
            if (job.hidden || job.status in setOf(JobStatus.DONE, JobStatus.SKIPPED, JobStatus.ERROR)) return@withLock Result.success()
            if (job.answerOrigin == AnswerOrigin.MANUAL) {
                graph.queue.enqueue(id)
                return@withLock Result.success()
            }
            val initial = graph.settings.current()
            if (!initial.enabled) { graph.db.dao().setStatus(id, JobStatus.PAUSED); return@withLock Result.success() }
            try {
                coroutineScope {
                    val processing = async { process(job) }
                    val cancellation = launch {
                        graph.settings.flow.first { !it.enabled && it.cancelRunningOnDisable }
                        processing.cancel(CancellationException("Watch AI выключен"))
                    }
                    try { processing.await() } finally { cancellation.cancel() }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    val current = graph.db.dao().getJob(id)
                    if (current != null && !current.hidden && current.status !in setOf(JobStatus.DONE, JobStatus.SKIPPED, JobStatus.ERROR))
                        graph.db.dao().setStatus(id, JobStatus.PAUSED)
                    graph.log.event("PROCESSING_CANCELLED", id)
                }
                throw e
            } catch (_: ModeStoppedException) {
                graph.db.dao().getJob(id)?.let { graph.db.dao().updateJob(it.copy(status = JobStatus.PAUSED, attempts = (it.attempts - 1).coerceAtLeast(0))) }
                Result.success()
            } catch (_: NetworkPolicyException) {
                graph.db.dao().getJob(id)?.let { graph.db.dao().updateJob(it.copy(status = JobStatus.QUEUED,
                    attempts = (it.attempts - 1).coerceAtLeast(0), error = "Ожидается разрешённая сеть: проверьте Wi-Fi")) }
                Result.retry()
            } catch (e: GeminiException) {
                val attempts = graph.db.dao().getJob(id)?.attempts ?: 0
                graph.settings.update { it.copy(apiStatus = if (e.retryable) "Временная ошибка API" else e.message ?: "Ошибка API") }
                handleError(id, e.message ?: "Ошибка Gemini", e.retryable && attempts < MAX_API_ATTEMPTS && runAttemptCount < MAX_API_ATTEMPTS,
                    e.retryAfterSeconds)
            } catch (_: SecurityException) {
                handleError(id, "Нет доступа к фотографии. Разрешите доступ ко всем фото в настройках приложения.", false)
            } catch (e: CardLayoutException) {
                handleError(id, e.message ?: "Ответ не помещается в установленный лимит карточек", false)
            } catch (_: IOException) {
                handleError(id, "Не удалось прочитать фото или сохранить PNG. Проверьте наличие файла и свободное место.", runAttemptCount < 3)
            } catch (_: Exception) {
                handleError(id, "Не удалось обработать фото. Повторите попытку; проверьте доступ к фото и свободное место.", false)
            }
        }
    }

    private suspend fun process(original: PhotoJob): Result = withContext(Dispatchers.IO) {
        val id = original.id
        val settings = graph.settings.current()
        if (!Permissions.hasFullPhotoAccess(applicationContext)) throw SecurityException("No full image access")
        if (!settings.mobileData && !isUnmetered()) {
            graph.db.dao().setStatus(id, JobStatus.QUEUED, "Ожидается Wi-Fi или другая сеть без тарификации")
            return@withContext Result.retry()
        }
        val result = if (original.resultJson != null) GeminiResponseParser.parse(original.resultJson) else {
            if (original.attempts >= MAX_API_ATTEMPTS) throw GeminiException("Лимит повторных попыток исчерпан. Нажмите «Повторить» в истории.", false)
            graph.db.dao().setStatus(id, JobStatus.SENDING)
            waitUntilReady(Uri.parse(original.uri))
            val image = ImagePreparer(applicationContext).prepare(Uri.parse(original.uri))
            ensureActive()
            val currentSettings = graph.settings.current()
            // OFF never starts a queued API request; continuation after OFF is only for an already-started request.
            if (!currentSettings.enabled) {
                graph.db.dao().setStatus(id, JobStatus.PAUSED)
                return@withContext Result.success()
            }
            val key = graph.keys.read()
            if (key.isBlank()) throw GeminiException("Введите API-ключ Gemini в настройках", false)
            graph.db.dao().updateJob((graph.db.dao().getJob(id) ?: original).copy(
                status = JobStatus.ANALYZING, attempts = original.attempts + 1, updatedAt = System.currentTimeMillis(), error = null))
            graph.log.event("GEMINI_REQUEST", id, original.attempts + 1)
            graph.gemini.analyze(key, currentSettings.model, image, currentSettings.accurate, beforeSend = {
                val latest = graph.settings.current()
                if (!latest.enabled) throw ModeStoppedException()
                if (!Permissions.hasFullPhotoAccess(applicationContext)) throw SecurityException("Photo permission revoked")
                if (!latest.mobileData && !isUnmetered()) throw NetworkPolicyException()
            }).also { response ->
                val job = graph.db.dao().getJob(id) ?: original
                graph.db.dao().updateJob(job.copy(resultJson = GeminiResponseParser.json.encodeToString(AnalysisResult.serializer(), response), updatedAt = System.currentTimeMillis()))
                graph.settings.update { it.copy(apiStatus = "Подключён") }
            }
        }
        if (!result.hasTasks) {
            graph.db.dao().setStatus(id, JobStatus.SKIPPED, result.skipReason)
            return@withContext Result.success()
        }
        graph.db.dao().setStatus(id, JobStatus.RENDERING)
        val total = writeAnswerCards(graph, original, result)
        graph.watchSync.completeJob(id, expectedCards = total)
        graph.log.event("PROCESSING_COMPLETE", id)
        if (graph.settings.current().notifications) graph.notifications.completed(id, total)
        Result.success()
    }

    private suspend fun waitUntilReady(uri: Uri) {
        var previous = -1L
        repeat(12) {
            currentCoroutineContext().ensureActive()
            val state = applicationContext.contentResolver.query(uri,
                arrayOf(MediaStore.Images.Media.SIZE, MediaStore.Images.Media.IS_PENDING), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getLong(0) to (c.getInt(1) != 0) else null
            } ?: throw IOException("Source removed")
            if (!state.second && state.first > 0 && state.first == previous) {
                applicationContext.contentResolver.openInputStream(uri)?.use { if (it.read() < 0) throw IOException("Empty source") }
                    ?: throw IOException("No source stream")
                return
            }
            previous = if (!state.second) state.first else -1
            delay(750)
        }
        throw IOException("Source still being written")
    }
    private fun isUnmetered(): Boolean {
        val manager = applicationContext.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
    private suspend fun handleError(id: Long, message: String, retry: Boolean, retryAfter: Long? = null): Result {
        val job = graph.db.dao().getJob(id) ?: return Result.success()
        if (retry && retryAfter != null) {
            // Persist a delayed successor rather than sleeping in a ten-minute background worker.
            val exponential = 30L * (1L shl (job.attempts - 1).coerceIn(0, 10))
            val seconds = maxOf(exponential, retryAfter).coerceAtMost(86_400)
            graph.db.dao().updateJob(job.copy(status = JobStatus.QUEUED, error = message,
                nextAttemptAt = System.currentTimeMillis() + seconds * 1000, workRevision = job.workRevision + 1))
            graph.queue.enqueue(id)
            graph.log.event("PROCESSING_DELAYED", id, job.attempts)
            return Result.success()
        }
        graph.db.dao().setStatus(id, if (retry) JobStatus.QUEUED else JobStatus.ERROR, message)
        graph.log.event(if (retry) "PROCESSING_RETRY" else "PROCESSING_FAILED", id, runAttemptCount)
        return if (retry) Result.retry() else Result.failure()
    }
    companion object { const val MAX_API_ATTEMPTS = 5 }
}

private class ModeStoppedException : Exception()
private class NetworkPolicyException : Exception()
