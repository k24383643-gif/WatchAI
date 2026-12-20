package com.watchai.app.workers

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.watchai.app.AppGraph
import com.watchai.app.database.AnswerOrigin
import com.watchai.app.database.JobStatus
import com.watchai.app.database.OutputCard
import com.watchai.app.database.PhotoJob
import com.watchai.app.gemini.AnalysisResult
import com.watchai.app.gemini.GeminiResponseParser
import com.watchai.app.gemini.TaskCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ManualEditingTest {
    private lateinit var context: Context
    private lateinit var graph: AppGraph
    private lateinit var wm: WorkManager

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("watch-ai.db")
        // Isolate durable scheduling tests from Android graphics and the Application singleton.
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
                if (workerClassName == EditedAnswerWorker::class.java.name) object : Worker(appContext, workerParameters) {
                    override fun doWork() = Result.success()
                } else null
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(factory).build())
        wm = WorkManager.getInstance(context)
        graph = AppGraph(context)
    }

    @After fun tearDown() {
        wm.cancelAllWork().result.get()
        graph.scope.cancel()
        graph.db.close()
        WorkManagerTestInitHelper.closeWorkDatabase()
        context.deleteDatabase("watch-ai.db")
    }

    @Test fun editingWhileOffSavesManualRevisionWithoutNetworkOrChangingModeAndPreservesPriorSet() = runBlocking {
        graph.settings.update { it.copy(enabled = false) }
        val oldId = original()
        val freshId = graph.queue.saveEditedAnswer(oldId, corrected())
        val fresh = graph.db.dao().getJob(freshId)!!
        assertEquals(AnswerOrigin.MANUAL, fresh.answerOrigin)
        assertEquals(oldId, fresh.replacesJobId)
        assertEquals("content://media/external_primary/images/media/123", fresh.uri)
        assertEquals(corrected(), GeminiResponseParser.parse(fresh.resultJson!!))
        assertEquals(0, fresh.attempts)
        assertFalse(graph.settings.current().enabled)
        assertFalse(graph.db.dao().getJob(oldId)!!.hidden)
        assertEquals(1, graph.db.dao().outputsForJob(oldId).size)
        assertTrue(graph.db.dao().unfinished().isEmpty())
        assertEquals(listOf(freshId), graph.db.dao().unfinishedEdits().map { it.id })
        val work = wm.getWorkInfosForUniqueWork("edit-$freshId-r0").get().single()
        assertEquals(NetworkType.NOT_REQUIRED, work.constraints.requiredNetworkType)
        assertTrue(QueueCoordinator.LOCAL_EDIT_TAG in work.tags)
        assertFalse(QueueCoordinator.PROCESSING_TAG in work.tags)
        assertEquals(-1L, graph.db.dao().insertJob(originalJob()))
    }

    @Test fun repeatedConcurrentSaveReturnsOnePendingManualRevision() = runBlocking {
        graph.settings.update { it.copy(enabled = false) }
        val id = original()
        val ids = (1..6).map { async(Dispatchers.IO) { graph.queue.saveEditedAnswer(id, corrected()) } }.awaitAll()
        assertEquals(1, ids.toSet().size)
        assertEquals(1, graph.db.dao().unfinishedEdits().size)
        assertFalse(graph.db.dao().getJob(id)!!.hidden)
        assertNotNull(runCatching { graph.queue.saveEditedAnswer(id, corrected().copy(subject = "Another edit")) }.exceptionOrNull())
        assertEquals(1, graph.db.dao().unfinishedEdits().size)
    }

    @Test fun modePauseDoesNotPauseLocalEditsAndRecoveryRestoresThemAfterDatabaseReopen() = runBlocking {
        graph.settings.update { it.copy(enabled = false) }
        val oldId = original()
        val freshId = graph.queue.saveEditedAnswer(oldId, corrected())
        graph.db.dao().pauseAll()
        assertEquals(JobStatus.QUEUED, graph.db.dao().getJob(freshId)!!.status)
        graph.scope.cancel()
        graph.db.close()
        graph = AppGraph(context)
        assertEquals(AnswerOrigin.MANUAL, graph.db.dao().getJob(freshId)!!.answerOrigin)
        assertEquals(corrected(), GeminiResponseParser.parse(graph.db.dao().getJob(freshId)!!.resultJson!!))
        graph.queue.recoverEditedAnswers()
        assertTrue(wm.getWorkInfosForUniqueWork("edit-$freshId-r0").get().isNotEmpty())
        assertFalse(graph.settings.current().enabled)
        assertFalse(graph.db.dao().getJob(oldId)!!.hidden)
    }

    @Test fun invalidOrConflictingEditsNeverReplaceTheOriginal() = runBlocking {
        graph.settings.update { it.copy(enabled = true, mobileData = false) }
        val id = original()
        assertNotNull(runCatching { graph.queue.saveEditedAnswer(id, corrected().copy(cards = emptyList())) }.exceptionOrNull())
        assertTrue(graph.db.dao().unfinishedEdits().isEmpty())
        val reprocessId = graph.queue.reprocess(id)
        assertNotNull(runCatching { graph.queue.saveEditedAnswer(id, corrected()) }.exceptionOrNull())
        assertEquals(listOf(reprocessId), graph.db.dao().unfinished().map { it.id })
        assertFalse(graph.db.dao().getJob(id)!!.hidden)
        assertEquals(1, graph.db.dao().outputsForJob(id).size)
    }

    @Test fun retryingLocalEditDoesNotRequireWatchAiMode() = runBlocking {
        graph.settings.update { it.copy(enabled = false) }
        val id = graph.queue.saveEditedAnswer(original(), corrected())
        graph.db.dao().setStatus(id, JobStatus.ERROR, "temporary storage failure")
        graph.queue.retry(id)
        assertEquals(JobStatus.QUEUED, graph.db.dao().getJob(id)!!.status)
        assertEquals(1, graph.db.dao().getJob(id)!!.workRevision)
        assertFalse(graph.settings.current().enabled)
    }

    private suspend fun original(): Long {
        val id = graph.db.dao().insertJob(originalJob())
        graph.db.dao().insertOutput(OutputCard(jobId = id, ordinal = 1, questionNumber = "1", questionPage = 1,
            title = "Old answer", uri = "content://old-png", displayName = "WA_old.png"))
        return id
    }

    private fun originalJob() = PhotoJob(uri = "content://media/external_primary/images/media/123", createdAt = 10,
        sessionId = 1, displayName = "camera.jpg", identity = "original-media-identity", mediaId = 123,
        volume = "external_primary", capturedAt = 9, size = 900, status = JobStatus.DONE)

    private fun corrected() = AnalysisResult("Generic subject", true,
        listOf(TaskCard("1", "Generic question", "User supplied corrected answer", "User supplied conclusion", "high")))
}
