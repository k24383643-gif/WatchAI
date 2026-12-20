package com.watchai.app.database

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

object JobStatus {
    const val QUEUED = "QUEUED"
    const val SENDING = "SENDING"
    const val ANALYZING = "ANALYZING"
    const val RENDERING = "RENDERING"
    const val DONE = "DONE"
    const val ERROR = "ERROR"
    const val SKIPPED = "SKIPPED"
    const val PAUSED = "PAUSED"
}

object AnswerOrigin {
    const val GEMINI = "GEMINI"
    const val MANUAL = "MANUAL"
}

@Entity(tableName = "photo_jobs", indices = [Index(value = ["identity"], unique = true)])
data class PhotoJob(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uri: String,
    val status: String = JobStatus.QUEUED,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    val sessionId: Long,
    val displayName: String,
    val identity: String,
    val mediaId: Long,
    val volume: String,
    val capturedAt: Long,
    val size: Long,
    val error: String? = null,
    val resultJson: String? = null,
    val attempts: Int = 0,
    val workRevision: Int = 0,
    val hidden: Boolean = false,
    val nextAttemptAt: Long = 0,
    /** A manual fresh analysis replaces this record only after its whole new set is saved. */
    val replacesJobId: Long? = null,
    @ColumnInfo(defaultValue = "'GEMINI'") val answerOrigin: String = AnswerOrigin.GEMINI,
)

@Entity(tableName = "output_cards", indices = [Index(value = ["jobId", "ordinal"], unique = true)],
    foreignKeys = [ForeignKey(entity = PhotoJob::class, parentColumns = ["id"], childColumns = ["jobId"], onDelete = ForeignKey.CASCADE)])
data class OutputCard(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val jobId: Long,
    val ordinal: Int,
    val questionNumber: String,
    val questionPage: Int,
    val title: String,
    val uri: String,
    val displayName: String,
)

@Entity(tableName = "mode_sessions")
data class ModeSession(@PrimaryKey val id: Long, val startedAt: Long, val endedAt: Long? = null)

@Entity(tableName = "session_volumes", primaryKeys = ["sessionId", "volume"])
data class SessionVolume(val sessionId: Long, val volume: String, val version: String, val baselineGeneration: Long)

object WearTransferStatus {
    const val QUEUED = "QUEUED"
    const val SENDING = "SENDING"
    const val SYNCING = "SYNCING"
    const val DELIVERED = "DELIVERED"
    const val ERROR = "ERROR"
    const val DELETING = "DELETING"
}

/** Durable outbox. SYNCING means accepted by Play services; only a verified watch ACK means delivered. */
@Entity(tableName = "wear_transfers", indices = [Index(value = ["batchId"], unique = true)],
    foreignKeys = [ForeignKey(entity = PhotoJob::class, parentColumns = ["id"], childColumns = ["jobId"], onDelete = ForeignKey.CASCADE)])
data class WearTransfer(
    @PrimaryKey val jobId: Long,
    val batchId: String,
    val status: String = WearTransferStatus.QUEUED,
    val error: String? = null,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    val manifestSha256: String? = null,
    val deliveredAt: Long? = null,
    val watchName: String? = null,
    val attempts: Int = 0,
    val publicationToken: String = batchId,
)

@Dao
interface WatchDao {
    @Query("SELECT * FROM photo_jobs WHERE hidden=0 ORDER BY createdAt DESC, id DESC")
    fun observeJobs(): Flow<List<PhotoJob>>
    @Query("SELECT * FROM output_cards ORDER BY jobId DESC, ordinal")
    fun observeOutputs(): Flow<List<OutputCard>>
    @Query("SELECT * FROM photo_jobs WHERE id=:id") suspend fun getJob(id: Long): PhotoJob?
    @Query("SELECT * FROM output_cards WHERE jobId=:id ORDER BY ordinal") suspend fun outputsForJob(id: Long): List<OutputCard>
    @Query("SELECT * FROM output_cards") suspend fun allOutputs(): List<OutputCard>
    @Query("DELETE FROM output_cards WHERE id=:id") suspend fun deleteOutput(id: Long)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertJob(job: PhotoJob): Long
    @Update suspend fun updateJob(job: PhotoJob)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertOutput(card: OutputCard)
    @Query("SELECT * FROM photo_jobs WHERE hidden=0 AND volume!='local' AND answerOrigin!='MANUAL' AND status IN ('QUEUED','PAUSED','SENDING','ANALYZING','RENDERING') ORDER BY createdAt,id")
    suspend fun unfinished(): List<PhotoJob>
    @Query("SELECT * FROM photo_jobs WHERE hidden=0 AND answerOrigin='MANUAL' AND status IN ('QUEUED','PAUSED','RENDERING') ORDER BY createdAt,id")
    suspend fun unfinishedEdits(): List<PhotoJob>
    @Query("UPDATE photo_jobs SET status=:status,error=:error,updatedAt=:time WHERE id=:id")
    suspend fun setStatus(id: Long, status: String, error: String? = null, time: Long = System.currentTimeMillis())
    @Query("UPDATE photo_jobs SET status='PAUSED',updatedAt=:time WHERE answerOrigin!='MANUAL' AND status IN ('QUEUED','SENDING','ANALYZING','RENDERING')")
    suspend fun pauseAll(time: Long = System.currentTimeMillis())
    @Query("UPDATE photo_jobs SET hidden=1,resultJson=NULL,error=NULL,uri='',displayName='',size=0,capturedAt=0,mediaId=0,volume='',status='SKIPPED'") suspend fun hideHistory()
    @Query("SELECT * FROM photo_jobs WHERE replacesJobId=:id AND hidden=0 AND status IN ('QUEUED','PAUSED','SENDING','ANALYZING','RENDERING') ORDER BY id DESC LIMIT 1")
    suspend fun pendingReplacement(id: Long): PhotoJob?
    @Query("UPDATE photo_jobs SET hidden=1 WHERE id=:id") suspend fun hideReplacedJob(id: Long)
    @Query("SELECT DISTINCT old.* FROM photo_jobs AS old INNER JOIN photo_jobs AS fresh ON fresh.replacesJobId=old.id WHERE old.hidden=1 AND fresh.status='DONE' AND EXISTS(SELECT 1 FROM output_cards WHERE output_cards.jobId=old.id)")
    suspend fun replacedJobsAwaitingCleanup(): List<PhotoJob>
    @Query("UPDATE photo_jobs SET status='ERROR',error='Создание примера было прервано. Нажмите «Создать пример» ещё раз.' WHERE volume='local' AND status='RENDERING'")
    suspend fun interruptOldDemos()
    @Query("DELETE FROM output_cards") suspend fun clearOutputs()
    @Insert suspend fun insertSession(session: ModeSession)
    @Query("UPDATE mode_sessions SET endedAt=:endedAt WHERE id=:id") suspend fun endSession(id: Long, endedAt: Long)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertVolume(volume: SessionVolume)
    @Query("SELECT * FROM session_volumes WHERE sessionId=:id") suspend fun volumes(id: Long): List<SessionVolume>
    @Query("SELECT * FROM wear_transfers ORDER BY createdAt DESC,jobId DESC")
    fun observeTransfers(): Flow<List<WearTransfer>>
    @Query("SELECT * FROM wear_transfers WHERE jobId=:jobId") suspend fun getTransfer(jobId: Long): WearTransfer?
    @Query("SELECT * FROM wear_transfers WHERE batchId=:batchId") suspend fun transferForBatch(batchId: String): WearTransfer?
    @Query("SELECT * FROM wear_transfers ORDER BY createdAt,jobId") suspend fun allTransfers(): List<WearTransfer>
    @Query("SELECT * FROM wear_transfers WHERE status IN ('QUEUED','SENDING','DELETING') ORDER BY createdAt,jobId")
    suspend fun pendingTransfers(): List<WearTransfer>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertTransfer(transfer: WearTransfer): Long
    @Update suspend fun updateTransfer(transfer: WearTransfer)
    @Query("UPDATE wear_transfers SET status=:status,error=:error,updatedAt=:time WHERE jobId=:jobId AND status!='DELETING'")
    suspend fun setTransferStatus(jobId: Long, status: String, error: String? = null, time: Long = System.currentTimeMillis())
    @Query("UPDATE wear_transfers SET status='DELETING',error=NULL,updatedAt=:time")
    suspend fun markTransfersForDeletion(time: Long = System.currentTimeMillis())
    @Query("UPDATE wear_transfers SET status='DELETING',error=NULL,updatedAt=:time WHERE jobId=:jobId")
    suspend fun markTransferForDeletion(jobId: Long, time: Long = System.currentTimeMillis())
    @Query("DELETE FROM wear_transfers WHERE jobId=:jobId AND status='DELETING'")
    suspend fun removeDeletedTransfer(jobId: Long)
    @Query("SELECT id FROM photo_jobs WHERE status='DONE' AND hidden=0 AND EXISTS(SELECT 1 FROM output_cards WHERE output_cards.jobId=photo_jobs.id) ORDER BY createdAt,id")
    suspend fun completedJobsWithOutputs(): List<Long>
}

@Database(entities = [PhotoJob::class, OutputCard::class, ModeSession::class, SessionVolume::class, WearTransfer::class], version = 4, exportSchema = true)
abstract class WatchDatabase : RoomDatabase() {
    abstract fun dao(): WatchDao
    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS `wear_transfers` (`jobId` INTEGER NOT NULL, `batchId` TEXT NOT NULL, `status` TEXT NOT NULL, `error` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `manifestSha256` TEXT, `deliveredAt` INTEGER, `watchName` TEXT, `attempts` INTEGER NOT NULL, `publicationToken` TEXT NOT NULL, PRIMARY KEY(`jobId`), FOREIGN KEY(`jobId`) REFERENCES `photo_jobs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)""")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_wear_transfers_batchId` ON `wear_transfers` (`batchId`)")
            }
        }
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `photo_jobs` ADD COLUMN `replacesJobId` INTEGER")
            }
        }
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `photo_jobs` ADD COLUMN `answerOrigin` TEXT NOT NULL DEFAULT 'GEMINI'")
            }
        }
        fun create(context: Context) = Room.databaseBuilder(context, WatchDatabase::class.java, "watch-ai.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build()
    }
}

/** Local publication and replacement are atomic; file/Data Layer cleanup is recovered afterwards. */
internal suspend fun WatchDatabase.completeJobWithReplacement(jobId: Long, transfer: WearTransfer?, expectedCards: Int? = null): Long? = withTransaction {
    val dao = dao()
    val job = requireNotNull(dao.getJob(jobId)) { "Задание отсутствует" }
    check(!job.hidden) { "История этого задания очищена" }
    val cards = dao.outputsForJob(jobId)
    check(cards.isNotEmpty() && cards.map { it.ordinal } == (1..cards.size).toList() &&
        (expectedCards == null || cards.size == expectedCards)) { "Новый комплект карточек ещё не сохранён полностью" }
    val replacedId = job.replacesJobId
    if (replacedId != null) {
        check(replacedId != jobId && dao.getJob(replacedId) != null) { "Исходное задание отсутствует" }
        dao.hideReplacedJob(replacedId)
        dao.markTransferForDeletion(replacedId)
    }
    dao.setStatus(jobId, JobStatus.DONE)
    if (transfer != null) {
        require(transfer.jobId == jobId)
        dao.insertTransfer(transfer)
    }
    replacedId
}
