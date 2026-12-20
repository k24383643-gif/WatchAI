package com.watchai.app.workers

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.watchai.app.AppGraph
import com.watchai.app.database.PhotoJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class QueueNetworkConstraintsTest {
    private lateinit var context: Context
    private lateinit var graph: AppGraph
    private lateinit var workManager: WorkManager

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("watch-ai.db")
        val configuration = Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
        workManager = WorkManager.getInstance(context)
        assertNotNull(WorkManagerTestInitHelper.getTestDriver(context))
        // The real graph is used, but its lifecycle collector is intentionally not started.
        graph = AppGraph(context)
    }

    @After fun tearDown() {
        workManager.cancelAllWork().result.get()
        graph.scope.cancel()
        graph.db.close()
        WorkManagerTestInitHelper.closeWorkDatabase()
        context.deleteDatabase("watch-ai.db")
    }

    @Test fun enablingMobileDataWhileOffUpdatesTheExistingQueuedWorkWithoutDuplicatingIt() = runBlocking {
        graph.settings.update { it.copy(enabled = true, mobileData = false, cancelRunningOnDisable = false) }
        val id = graph.db.dao().insertJob(PhotoJob(
            uri = "content://media/external_primary/images/media/500",
            createdAt = 1_700_000_001_000L,
            sessionId = 7,
            displayName = "camera-network-test.jpg",
            identity = "external_primary:network-test:500:101",
            mediaId = 500,
            volume = "external_primary",
            capturedAt = 1_700_000_001_000L,
            size = 4096,
        ))
        val uniqueName = "photo-$id-r0"
        graph.queue.enqueue(id)
        val original = unfinished(uniqueName).single()
        assertEquals(WorkInfo.State.ENQUEUED, original.state)
        assertEquals(NetworkType.UNMETERED, original.constraints.requiredNetworkType)

        // Simulate OFF without cancellation, editing the network policy, and then ON.
        graph.settings.update { it.copy(enabled = false) }
        graph.settings.update { it.copy(mobileData = true) }
        graph.settings.update { it.copy(enabled = true) }
        graph.queue.recover()

        val updated = unfinished(uniqueName).single()
        assertEquals(original.id, updated.id)
        assertEquals(WorkInfo.State.ENQUEUED, updated.state)
        assertEquals(NetworkType.CONNECTED, updated.constraints.requiredNetworkType)
        assertEquals(1, graph.db.dao().unfinished().size)
        // Constraints remain unmet in TestScheduler: the image worker never runs in this test.
        assertEquals(0, graph.db.dao().getJob(id)!!.attempts)
    }

    private fun unfinished(name: String) = workManager.getWorkInfosForUniqueWork(name).get().filter { !it.state.isFinished }
}
