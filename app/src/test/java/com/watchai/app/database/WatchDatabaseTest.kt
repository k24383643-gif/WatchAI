package com.watchai.app.database

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.watchai.app.monitoring.PhotoPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WatchDatabaseTest {
    private lateinit var context: Context
    private lateinit var db: WatchDatabase

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, WatchDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun tearDown() {
        db.close()
        context.deleteDatabase(PERSISTENCE_DB)
    }

    @Test fun repeatedMediaStoreEventsInsertExactlyOneJobEvenConcurrently() = runBlocking {
        val inserts = (1..10).map { async(Dispatchers.IO) { db.dao().insertJob(job()) } }.awaitAll()
        assertEquals(1, inserts.count { it > 0 })
        assertEquals(9, inserts.count { it == -1L })
        assertEquals(1, db.dao().unfinished().size)
    }

    @Test fun separatePhotosInABurstAreAllPersisted() = runBlocking {
        (1L..10L).map { index ->
            async(Dispatchers.IO) { db.dao().insertJob(job(mediaId = 500 + index, generation = 100 + index)) }
        }.awaitAll()
        assertEquals(10, db.dao().unfinished().size)
        assertEquals(10, db.dao().unfinished().map { it.identity }.toSet().size)
    }

    @Test fun clearingHistoryKeepsADeduplicationTombstone() = runBlocking {
        val id = db.dao().insertJob(job())
        db.dao().hideHistory()
        assertEquals(-1L, db.dao().insertJob(job()))
        assertTrue(db.dao().getJob(id)!!.hidden)
        assertTrue(db.dao().unfinished().isEmpty())
    }

    @Test fun retryingAnOutputDoesNotDuplicateItsOrdinal() = runBlocking {
        val id = db.dao().insertJob(job())
        val first = OutputCard(jobId = id, ordinal = 1, questionNumber = "32", questionPage = 1,
            title = "Вопрос", uri = "content://media/external_primary/images/media/900", displayName = "test.png")
        db.dao().insertOutput(first)
        db.dao().insertOutput(first.copy(uri = "content://media/external_primary/images/media/901"))
        val outputs = db.dao().outputsForJob(id)
        assertEquals(1, outputs.size)
        assertEquals(1, outputs.single().ordinal)
        assertTrue(outputs.single().uri.endsWith("/901"))
    }

    @Test fun onlyUnfinishedJobsAreRecoverableAndPermanentErrorsStayStopped() = runBlocking {
        val expected = setOf(JobStatus.QUEUED, JobStatus.PAUSED, JobStatus.SENDING, JobStatus.ANALYZING, JobStatus.RENDERING)
        (expected + setOf(JobStatus.DONE, JobStatus.ERROR, JobStatus.SKIPPED)).forEachIndexed { index, status ->
            db.dao().insertJob(job(mediaId = index.toLong() + 1).copy(status = status))
        }
        assertEquals(expected, db.dao().unfinished().map { it.status }.toSet())
    }

    @Test fun sessionBaselineAndInflightQueueSurviveARealDatabaseReopen() = runBlocking {
        context.deleteDatabase(PERSISTENCE_DB)
        var persistent = persistentDatabase()
        try {
            persistent.dao().insertSession(ModeSession(7, 1_700_000_000_000L))
            val baseline = SessionVolume(7, "external_primary", "version-a", 100)
            persistent.dao().insertVolume(baseline)
            val original = job().copy(status = JobStatus.ANALYZING, attempts = 2,
                resultJson = "cached-structured-answer", workRevision = 1)
            val id = persistent.dao().insertJob(original)
            persistent.close()
            persistent = persistentDatabase()
            val restored = persistent.dao().getJob(id)
            assertNotNull(restored)
            assertEquals(original.copy(id = id), restored)
            assertEquals(listOf(baseline), persistent.dao().volumes(7))
            assertEquals(listOf(id), persistent.dao().unfinished().map { it.id })
            assertEquals(-1L, persistent.dao().insertJob(original))
        } finally { persistent.close() }
    }

    private fun persistentDatabase() = Room.databaseBuilder(context, WatchDatabase::class.java, PERSISTENCE_DB)
        .allowMainThreadQueries().build()

    private fun job(mediaId: Long = 500, generation: Long = 101) = PhotoJob(
        uri = "content://media/external_primary/images/media/$mediaId",
        createdAt = 1_700_000_001_000L,
        sessionId = 7,
        displayName = "camera-test.jpg",
        identity = PhotoPolicy.identity("external_primary", "version-a", mediaId, generation),
        mediaId = mediaId,
        volume = "external_primary",
        capturedAt = 1_700_000_001_000L,
        size = 4096,
    )

    companion object { private const val PERSISTENCE_DB = "watch-ai-queue-persistence-test.db" }
}
