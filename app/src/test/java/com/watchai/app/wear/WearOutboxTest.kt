package com.watchai.app.wear

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.watchai.app.database.JobStatus
import com.watchai.app.database.PhotoJob
import com.watchai.app.database.WatchDatabase
import com.watchai.app.database.WearTransfer
import com.watchai.app.database.WearTransferStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WearOutboxTest {
    private lateinit var context: Context
    private lateinit var db: WatchDatabase
    private val dbName = "wear-outbox-test.db"
    private val batchId = "228c80e7-cb88-4eb7-a4ad-cd1b34c0cad3"

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(dbName)
        db = Room.inMemoryDatabaseBuilder(context, WatchDatabase::class.java).allowMainThreadQueries().build()
    }
    @After fun tearDown() { db.close(); context.deleteDatabase(dbName) }

    @Test fun onlyOneStableBatchCanBeCreatedForACompletedPhoto() = runBlocking {
        val jobId = db.dao().insertJob(job())
        val outbox = WearTransfer(jobId = jobId, batchId = batchId, createdAt = 10)
        assertTrue(db.dao().insertTransfer(outbox) != -1L)
        assertEquals(-1L, db.dao().insertTransfer(outbox.copy(batchId = "86eedff1-05f8-4652-ac77-493321f2d33c")))
        assertEquals(batchId, db.dao().getTransfer(jobId)!!.batchId)
        assertEquals(1, db.dao().observeTransfers().first().size)
    }

    @Test fun completionAndOutboxInsertionRollbackTogether() = runBlocking {
        val jobId = db.dao().insertJob(job().copy(status = JobStatus.RENDERING))
        runCatching {
            db.withTransaction {
                db.dao().setStatus(jobId, JobStatus.DONE)
                db.dao().insertTransfer(WearTransfer(jobId = jobId, batchId = batchId, createdAt = 10))
                throw IllegalStateException("simulate process interruption before commit")
            }
        }
        assertEquals(JobStatus.RENDERING, db.dao().getJob(jobId)!!.status)
        assertTrue(db.dao().allTransfers().isEmpty())
    }

    @Test fun recoveryNeverResendsAcceptedOrDeliveredOrExhaustedTransfers() = runBlocking {
        val statuses = listOf(WearTransferStatus.QUEUED, WearTransferStatus.SENDING, WearTransferStatus.SYNCING,
            WearTransferStatus.DELIVERED, WearTransferStatus.ERROR, WearTransferStatus.DELETING)
        statuses.forEachIndexed { index, status ->
            val id = db.dao().insertJob(job(index.toLong() + 1))
            db.dao().insertTransfer(WearTransfer(jobId = id, batchId = "batch-$index", createdAt = index.toLong(), status = status))
        }
        assertEquals(setOf(WearTransferStatus.QUEUED, WearTransferStatus.SENDING, WearTransferStatus.DELETING),
            db.dao().pendingTransfers().map { it.status }.toSet())
    }

    @Test fun cleanupRemainsDurableAfterOutputsAndHistoryAreCleared() = runBlocking {
        val id = db.dao().insertJob(job())
        db.dao().insertTransfer(WearTransfer(jobId = id, batchId = batchId, createdAt = 10))
        db.dao().markTransfersForDeletion()
        db.dao().clearOutputs()
        db.dao().hideHistory()
        db.dao().setTransferStatus(id, WearTransferStatus.SYNCING)
        assertEquals(WearTransferStatus.DELETING, db.dao().getTransfer(id)!!.status)
        db.dao().removeDeletedTransfer(id)
        assertTrue(db.dao().allTransfers().isEmpty())
    }

    @Test fun realV1DatabaseMigratesWithoutLosingPhotosCardsOrModeSessions() = runBlocking {
        val schemaFile = listOf(File("schemas/com.watchai.app.database.WatchDatabase/1.json"),
            File("app/schemas/com.watchai.app.database.WatchDatabase/1.json")).first { it.exists() }
        val schema = JSONObject(schemaFile.readText()).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName).callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(database: SupportSQLiteDatabase) {
                    val entities = schema.getJSONArray("entities")
                    for (i in 0 until entities.length()) {
                        val entity = entities.getJSONObject(i)
                        val table = entity.getString("tableName")
                        database.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                        val indices = entity.optJSONArray("indices")
                        if (indices != null) for (j in 0 until indices.length()) database.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.writableDatabase.execSQL("""INSERT INTO photo_jobs(id,uri,status,createdAt,updatedAt,sessionId,displayName,identity,mediaId,volume,capturedAt,size,error,resultJson,attempts,workRevision,hidden,nextAttemptAt) VALUES(7,'content://old','DONE',10,10,1,'camera.jpg','old-identity',12,'external_primary',10,900,NULL,'{}',0,0,0,0)""")
        helper.writableDatabase.execSQL("""INSERT INTO output_cards(id,jobId,ordinal,questionNumber,questionPage,title,uri,displayName) VALUES(5,7,1,'32',1,'Теорема','content://card','card.png')""")
        helper.writableDatabase.execSQL("INSERT INTO mode_sessions(id,startedAt,endedAt) VALUES(1,10,NULL)")
        helper.close()
        val migrated = Room.databaseBuilder(context, WatchDatabase::class.java, dbName)
            .addMigrations(WatchDatabase.MIGRATION_1_2, WatchDatabase.MIGRATION_2_3, WatchDatabase.MIGRATION_3_4).allowMainThreadQueries().build()
        try {
            assertEquals("old-identity", migrated.dao().getJob(7)!!.identity)
            assertEquals("32", migrated.dao().outputsForJob(7).single().questionNumber)
            assertTrue(migrated.dao().allTransfers().isEmpty())
            migrated.dao().insertTransfer(WearTransfer(jobId = 7, batchId = batchId, createdAt = 11, publicationToken = "new-publication"))
            assertEquals("new-publication", migrated.dao().getTransfer(7)!!.publicationToken)
        } finally { migrated.close() }
    }

    @Test fun stableOutboxIdentitySurvivesDatabaseReopen() = runBlocking {
        var persistent = Room.databaseBuilder(context, WatchDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            val jobId = persistent.dao().insertJob(job())
            val record = WearTransfer(jobId = jobId, batchId = batchId, createdAt = 11,
                status = WearTransferStatus.SYNCING, manifestSha256 = "a".repeat(64), attempts = 2, publicationToken = "new-publication")
            persistent.dao().insertTransfer(record)
            persistent.close()
            persistent = Room.databaseBuilder(context, WatchDatabase::class.java, dbName).allowMainThreadQueries().build()
            assertEquals(record, persistent.dao().getTransfer(jobId))
            assertTrue(persistent.dao().pendingTransfers().isEmpty())
        } finally { persistent.close() }
    }

    private fun job(mediaId: Long = 1) = PhotoJob(uri = "content://media/$mediaId", createdAt = 10,
        sessionId = 1, displayName = "camera.jpg", identity = "media:$mediaId", mediaId = mediaId,
        volume = "external_primary", capturedAt = 10, size = 100, status = JobStatus.DONE)
}
