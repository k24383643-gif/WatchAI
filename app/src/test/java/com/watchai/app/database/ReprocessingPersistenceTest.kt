package com.watchai.app.database

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReprocessingPersistenceTest {
    private lateinit var context: Context
    private lateinit var db: WatchDatabase
    private val databaseName = "reprocessing-migration-test.db"

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(databaseName)
        db = Room.inMemoryDatabaseBuilder(context, WatchDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun tearDown() { db.close(); context.deleteDatabase(databaseName) }

    @Test fun v2MigrationKeepsExistingPhotoCardsAndDeliveredBatch() = runBlocking { verifyMigration(2) }

    @Test fun v3MigrationKeepsDataAndDefaultsExistingAnswersToGeminiOrigin() = runBlocking { verifyMigration(3) }

    private suspend fun verifyMigration(fromVersion: Int) {
        val schemaFile = listOf(File("schemas/com.watchai.app.database.WatchDatabase/$fromVersion.json"),
            File("app/schemas/com.watchai.app.database.WatchDatabase/$fromVersion.json")).first { it.exists() }
        val schema = JSONObject(schemaFile.readText()).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(databaseName).callback(object : SupportSQLiteOpenHelper.Callback(fromVersion) {
                override fun onCreate(database: SupportSQLiteDatabase) {
                    val entities = schema.getJSONArray("entities")
                    for (index in 0 until entities.length()) {
                        val entity = entities.getJSONObject(index)
                        val table = entity.getString("tableName")
                        database.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                        val indices = entity.optJSONArray("indices")
                        if (indices != null) for (j in 0 until indices.length())
                            database.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.writableDatabase.execSQL("""INSERT INTO photo_jobs(id,uri,status,createdAt,updatedAt,sessionId,displayName,identity,mediaId,volume,capturedAt,size,error,resultJson,attempts,workRevision,hidden,nextAttemptAt) VALUES(23,'content://source','DONE',10,11,1,'camera.jpg','media-original-identity',12,'external_primary',10,900,NULL,'old-answer',2,0,0,0)""")
        helper.writableDatabase.execSQL("""INSERT INTO output_cards(id,jobId,ordinal,questionNumber,questionPage,title,uri,displayName) VALUES(5,23,1,'32',1,'Вопрос','content://card','WA_old.png')""")
        helper.writableDatabase.execSQL("""INSERT INTO wear_transfers(jobId,batchId,status,error,createdAt,updatedAt,manifestSha256,deliveredAt,watchName,attempts,publicationToken) VALUES(23,'old-batch','DELIVERED',NULL,10,11,'old-digest',11,'Watch',1,'old-token')""")
        helper.close()
        val migrated = persistentDatabase()
        try {
            val original = migrated.dao().getJob(23)!!
            assertNull(original.replacesJobId)
            assertEquals(AnswerOrigin.GEMINI, original.answerOrigin)
            assertEquals("content://source", original.uri)
            assertEquals("old-answer", original.resultJson)
            assertEquals("media-original-identity", original.identity)
            assertEquals(2, original.attempts)
            assertFalse(original.hidden)
            assertEquals("WA_old.png", migrated.dao().outputsForJob(23).single().displayName)
            assertEquals("old-token", migrated.dao().getTransfer(23)!!.publicationToken)
            assertEquals(WearTransferStatus.DELIVERED, migrated.dao().getTransfer(23)!!.status)
            val fresh = migrated.dao().insertJob(original.copy(id = 0, identity = "manual:new", replacesJobId = 23,
                status = JobStatus.QUEUED, resultJson = null))
            assertEquals(23L, migrated.dao().getJob(fresh)!!.replacesJobId)
        } finally { migrated.close() }
    }

    @Test fun successfulReplacementAtomicallyHidesOnlyOldJobAndCreatesIndependentOutbox() = runBlocking {
        val oldId = insertOriginal()
        val freshId = insertFresh(oldId)
        db.dao().insertOutput(output(freshId, 1))
        val batch = WearTransfer(jobId = freshId, batchId = "fresh-batch", createdAt = 20)
        assertEquals(oldId, db.completeJobWithReplacement(freshId, batch, expectedCards = 1))
        assertEquals(JobStatus.DONE, db.dao().getJob(freshId)!!.status)
        assertTrue(db.dao().getJob(oldId)!!.hidden)
        assertEquals("content://media/external_primary/images/media/123", db.dao().getJob(oldId)!!.uri)
        assertEquals("old-batch", db.dao().getTransfer(oldId)!!.batchId)
        assertEquals(WearTransferStatus.DELETING, db.dao().getTransfer(oldId)!!.status)
        assertEquals("fresh-batch", db.dao().getTransfer(freshId)!!.batchId)
        assertEquals(WearTransferStatus.QUEUED, db.dao().getTransfer(freshId)!!.status)
        // Old files remain journalled until the verified MediaStore deletion succeeds.
        assertEquals(1, db.dao().outputsForJob(oldId).size)
        assertEquals(listOf(oldId), db.dao().replacedJobsAwaitingCleanup().map { it.id })
        assertEquals(-1L, db.dao().insertJob(original()))
        db.completeJobWithReplacement(freshId, batch.copy(batchId = "must-not-rotate"), expectedCards = 1)
        assertEquals("fresh-batch", db.dao().getTransfer(freshId)!!.batchId)
    }

    @Test fun incompleteNewSetNeverHidesOrDeletesThePriorSet() = runBlocking {
        val oldId = insertOriginal()
        val freshId = insertFresh(oldId)
        db.dao().insertOutput(output(freshId, 1))
        val error = runCatching { db.completeJobWithReplacement(freshId,
            WearTransfer(jobId = freshId, batchId = "fresh-batch", createdAt = 20), expectedCards = 2) }.exceptionOrNull()
        assertNotNull(error)
        assertPriorSetIntact(oldId)
        assertEquals(JobStatus.RENDERING, db.dao().getJob(freshId)!!.status)
        assertNull(db.dao().getTransfer(freshId))
        assertTrue(db.dao().replacedJobsAwaitingCleanup().isEmpty())
    }

    @Test fun transactionFailureRollsBackOldVisibilityOldDeletionAndFreshCompletionTogether() = runBlocking {
        val oldId = insertOriginal()
        val freshId = insertFresh(oldId)
        db.dao().insertOutput(output(freshId, 1))
        // The transfer validation fails after the preceding SQL updates, before commit.
        assertNotNull(runCatching { db.completeJobWithReplacement(freshId,
            WearTransfer(jobId = oldId, batchId = "wrong-job", createdAt = 20), expectedCards = 1) }.exceptionOrNull())
        assertPriorSetIntact(oldId)
        assertEquals(JobStatus.RENDERING, db.dao().getJob(freshId)!!.status)
        assertNull(db.dao().getTransfer(freshId))
    }

    @Test fun errorOrNoTasksInNewAnalysisPreservesPreviousCardsAndDoesNotQualifyForCleanup() = runBlocking {
        val oldId = insertOriginal()
        val freshId = insertFresh(oldId)
        for (status in listOf(JobStatus.ERROR, JobStatus.SKIPPED, JobStatus.PAUSED)) {
            db.dao().setStatus(freshId, status, "fresh analysis did not complete")
            assertPriorSetIntact(oldId)
            assertTrue(db.dao().replacedJobsAwaitingCleanup().isEmpty())
        }
    }

    @Test fun clearHistoryPurgesSensitiveFieldsOfAlreadyHiddenReplacedJobsAndKeepsAllDedupIdentities() = runBlocking {
        val oldId = insertOriginal()
        val freshId = insertFresh(oldId)
        db.dao().insertOutput(output(freshId, 1))
        db.completeJobWithReplacement(freshId, null, 1)
        val unrelated = original().copy(identity = "unrelated-identity", uri = "content://another-source", resultJson = "other answer")
        val unrelatedId = db.dao().insertJob(unrelated)
        db.dao().hideReplacedJob(unrelatedId)
        db.dao().hideHistory()
        for (id in listOf(oldId, freshId, unrelatedId)) {
            val cleared = db.dao().getJob(id)!!
            assertTrue(cleared.hidden)
            assertNull(cleared.resultJson)
            assertNull(cleared.error)
            assertEquals("", cleared.uri)
            assertEquals("", cleared.displayName)
            assertEquals("", cleared.volume)
            assertEquals(0L, cleared.mediaId)
            assertEquals(0L, cleared.size)
            assertEquals(0L, cleared.capturedAt)
        }
        assertEquals("original-media-identity", db.dao().getJob(oldId)!!.identity)
        assertEquals("unrelated-identity", db.dao().getJob(unrelatedId)!!.identity)
        assertEquals(-1L, db.dao().insertJob(original()))
        assertEquals(-1L, db.dao().insertJob(unrelated))
    }

    @Test fun committedReplacementCleanupAndBothBatchIdentitiesSurviveProcessReopen() = runBlocking {
        var persistent = persistentDatabase()
        try {
            val oldId = persistent.dao().insertJob(original())
            persistent.dao().insertOutput(output(oldId, 1))
            persistent.dao().insertTransfer(WearTransfer(jobId = oldId, batchId = "old-batch", createdAt = 10))
            val freshId = persistent.dao().insertJob(original().copy(identity = "manual:fresh", status = JobStatus.RENDERING, replacesJobId = oldId))
            persistent.dao().insertOutput(output(freshId, 1))
            persistent.completeJobWithReplacement(freshId, WearTransfer(jobId = freshId, batchId = "fresh-batch", createdAt = 20), 1)
            persistent.close()
            persistent = persistentDatabase()
            assertEquals(listOf(oldId), persistent.dao().replacedJobsAwaitingCleanup().map { it.id })
            assertEquals(WearTransferStatus.DELETING, persistent.dao().getTransfer(oldId)!!.status)
            assertEquals("old-batch", persistent.dao().getTransfer(oldId)!!.batchId)
            assertEquals("fresh-batch", persistent.dao().getTransfer(freshId)!!.batchId)
            persistent.dao().deleteOutput(persistent.dao().outputsForJob(oldId).single().id)
            assertTrue(persistent.dao().replacedJobsAwaitingCleanup().isEmpty())
            assertEquals(1, persistent.dao().outputsForJob(freshId).size)
        } finally { persistent.close() }
    }

    private suspend fun insertOriginal(): Long {
        val id = db.dao().insertJob(original())
        db.dao().insertOutput(output(id, 1))
        db.dao().insertTransfer(WearTransfer(jobId = id, batchId = "old-batch", createdAt = 10, status = WearTransferStatus.DELIVERED))
        return id
    }

    private suspend fun insertFresh(oldId: Long) = db.dao().insertJob(original().copy(identity = "manual:fresh", status = JobStatus.RENDERING,
        replacesJobId = oldId, resultJson = "fresh-answer"))

    private suspend fun assertPriorSetIntact(oldId: Long) {
        assertFalse(db.dao().getJob(oldId)!!.hidden)
        assertEquals(JobStatus.DONE, db.dao().getJob(oldId)!!.status)
        assertEquals(WearTransferStatus.DELIVERED, db.dao().getTransfer(oldId)!!.status)
        assertEquals(1, db.dao().outputsForJob(oldId).size)
    }

    private fun original() = PhotoJob(uri = "content://media/external_primary/images/media/123", createdAt = 10, sessionId = 1,
        displayName = "camera.jpg", identity = "original-media-identity", mediaId = 123, volume = "external_primary",
        capturedAt = 9, size = 900, status = JobStatus.DONE, resultJson = "old-answer")

    private fun output(jobId: Long, ordinal: Int) = OutputCard(jobId = jobId, ordinal = ordinal, questionNumber = "32",
        questionPage = ordinal, title = "Вопрос", uri = "content://media/external_primary/images/media/${1000 + jobId * 10 + ordinal}",
        displayName = "WA_J${jobId}_C$ordinal.png")

    private fun persistentDatabase() = Room.databaseBuilder(context, WatchDatabase::class.java, databaseName)
        .addMigrations(WatchDatabase.MIGRATION_1_2, WatchDatabase.MIGRATION_2_3, WatchDatabase.MIGRATION_3_4).allowMainThreadQueries().build()
}
