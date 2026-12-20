package com.watchai.app.workers

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.watchai.app.AppGraph
import com.watchai.app.database.JobStatus
import com.watchai.app.database.OutputCard
import com.watchai.app.database.PhotoJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
class QueueReprocessTest {
    private lateinit var context: Context
    private lateinit var graph: AppGraph
    private lateinit var workManager: WorkManager

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("watch-ai.db")
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        workManager = WorkManager.getInstance(context)
        graph = AppGraph(context) // Lifecycle is not started; test constraints prevent network workers running.
    }

    @After fun tearDown() {
        workManager.cancelAllWork().result.get()
        graph.scope.cancel()
        graph.db.close()
        WorkManagerTestInitHelper.closeWorkDatabase()
        context.deleteDatabase("watch-ai.db")
    }

    @Test fun concurrentExplicitReprocessCreatesOneFreshJobAndNeverReusesCachedAnswer() = runBlocking {
        graph.settings.update { it.copy(enabled = true, mobileData = false, sessionId = 7) }
        val original = original()
        val oldId = graph.db.dao().insertJob(original)
        graph.db.dao().insertOutput(OutputCard(jobId = oldId, ordinal = 1, questionNumber = "32", questionPage = 1,
            title = "Старый ответ", uri = "content://old-output", displayName = "WA_old.png"))
        val ids = (1..10).map { async(Dispatchers.IO) { graph.queue.reprocess(oldId) } }.awaitAll()
        assertEquals(1, ids.toSet().size)
        val freshId = ids.singleOrNull() ?: ids.first()
        assertTrue(freshId != oldId)
        val fresh = graph.db.dao().getJob(freshId)!!
        assertEquals(oldId, fresh.replacesJobId)
        assertEquals(original.uri, fresh.uri)
        assertEquals(original.mediaId, fresh.mediaId)
        assertEquals(original.capturedAt, fresh.capturedAt)
        assertTrue(fresh.identity.startsWith("manual:$oldId:"))
        assertNull(fresh.resultJson)
        assertNull(fresh.error)
        assertEquals(0, fresh.attempts)
        assertEquals(0L, fresh.nextAttemptAt)
        assertEquals(JobStatus.QUEUED, fresh.status)
        assertEquals(listOf(freshId), graph.db.dao().unfinished().map { it.id })
        assertEquals(1, workManager.getWorkInfosForUniqueWork("photo-$freshId-r0").get().count { !it.state.isFinished })
        assertFalse(graph.db.dao().getJob(oldId)!!.hidden)
        assertEquals("cached-wrong-answer", graph.db.dao().getJob(oldId)!!.resultJson)
        assertEquals(1, graph.db.dao().outputsForJob(oldId).size)
        // A repeated MediaStore event still hits the untouched original identity.
        assertEquals(-1L, graph.db.dao().insertJob(original))
    }

    @Test fun disabledModeRejectsExplicitPhotoResendAndCreatesNothing() = runBlocking {
        graph.settings.update { it.copy(enabled = false) }
        val id = graph.db.dao().insertJob(original())
        assertNotNull(runCatching { graph.queue.reprocess(id) }.exceptionOrNull())
        assertEquals(1, graph.db.dao().observeJobs().first().size)
        assertTrue(graph.db.dao().unfinished().isEmpty())
        assertFalse(graph.db.dao().getJob(id)!!.hidden)
    }

    @Test fun skippedPhotoCanBeAnalyzedAgainButLocalDemoAndInflightJobCannot() = runBlocking {
        graph.settings.update { it.copy(enabled = true, mobileData = false) }
        val skipped = graph.db.dao().insertJob(original().copy(status = JobStatus.SKIPPED))
        assertTrue(graph.queue.reprocess(skipped) > skipped)
        val demo = graph.db.dao().insertJob(original().copy(identity = "demo", volume = "local"))
        assertNotNull(runCatching { graph.queue.reprocess(demo) }.exceptionOrNull())
        val waiting = graph.db.dao().insertJob(original().copy(identity = "waiting", status = JobStatus.ANALYZING))
        assertNotNull(runCatching { graph.queue.reprocess(waiting) }.exceptionOrNull())
    }

    private fun original() = PhotoJob(uri = "content://media/external_primary/images/media/123", createdAt = 10, sessionId = 1,
        displayName = "camera.jpg", identity = "original-media-identity", mediaId = 123, volume = "external_primary",
        capturedAt = 9, size = 900, status = JobStatus.DONE, resultJson = "cached-wrong-answer", attempts = 4, error = "old warning")
}
