package com.watchai.app.wear

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import com.watchai.app.AppGraph
import com.watchai.app.database.JobStatus
import com.watchai.app.database.OutputCard
import com.watchai.app.database.PhotoJob
import com.watchai.app.database.completeJobWithReplacement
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
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReplacementCleanupTest {
    private lateinit var context: Context
    private lateinit var graph: AppGraph
    private lateinit var media: TestMediaProvider

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("watch-ai.db")
        graph = AppGraph(context)
        media = TestMediaProvider().apply { attachInfo(context, ProviderInfo().apply { authority = MediaStore.AUTHORITY }) }
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, media)
    }

    @After fun tearDown() {
        graph.scope.cancel()
        graph.db.close()
        context.deleteDatabase("watch-ai.db")
    }

    @Test fun successfulReplacementDeletesOnlyItsOwnedAlbumPngAndKeepsOriginalAndUnrelatedHistory() = runBlocking {
        val oldId = graph.db.dao().insertJob(job("old"))
        media.rows[100] = Metadata(context.packageName, "DCIM/Camera/", "camera.jpg")
        media.rows[101] = Metadata(context.packageName, "Pictures/Watch AI/", "WA_old.png")
        media.rows[102] = Metadata("another.app", "Pictures/Watch AI/", "WA_foreign.png")
        graph.db.dao().insertOutput(output(oldId, 1, 101, "WA_old.png"))
        graph.db.dao().insertOutput(output(oldId, 2, 102, "WA_foreign.png"))
        graph.db.dao().insertOutput(output(oldId, 3, 100, "camera.jpg"))
        val unrelated = graph.db.dao().insertJob(job("unrelated"))
        media.rows[301] = Metadata(context.packageName, "Pictures/Watch AI/", "WA_unrelated.png")
        graph.db.dao().insertOutput(output(unrelated, 1, 301, "WA_unrelated.png"))
        val freshId = graph.db.dao().insertJob(job("fresh").copy(status = JobStatus.RENDERING, replacesJobId = oldId))
        media.rows[201] = Metadata(context.packageName, "Pictures/Watch AI/", "WA_fresh.png")
        graph.db.dao().insertOutput(output(freshId, 1, 201, "WA_fresh.png"))
        graph.db.completeJobWithReplacement(freshId, null, 1)

        graph.watchSync.cleanupReplacedOutputs()
        graph.watchSync.cleanupReplacedOutputs()

        assertEquals(listOf(101L), media.deleted)
        assertTrue(media.rows.containsKey(100))
        assertTrue(media.rows.containsKey(102))
        assertTrue(media.rows.containsKey(201))
        assertTrue(media.rows.containsKey(301))
        assertEquals(listOf(2, 3), graph.db.dao().outputsForJob(oldId).map { it.ordinal })
        assertEquals(1, graph.db.dao().outputsForJob(freshId).size)
        assertEquals(1, graph.db.dao().outputsForJob(unrelated).size)
        assertFalse(graph.db.dao().getJob(unrelated)!!.hidden)
    }

    @Test fun missingOldPngAfterInterruptedDeletionIsReconciledWithoutTouchingFreshSet() = runBlocking {
        val oldId = graph.db.dao().insertJob(job("old"))
        graph.db.dao().insertOutput(output(oldId, 1, 101, "WA_old.png"))
        val freshId = graph.db.dao().insertJob(job("fresh").copy(status = JobStatus.RENDERING, replacesJobId = oldId))
        media.rows[201] = Metadata(context.packageName, "Pictures/Watch AI/", "WA_fresh.png")
        graph.db.dao().insertOutput(output(freshId, 1, 201, "WA_fresh.png"))
        graph.db.completeJobWithReplacement(freshId, null, 1)
        // The old PNG was already deleted, but the process died before deleting its output row.
        assertTrue(graph.db.dao().outputsForJob(oldId).isNotEmpty())
        graph.watchSync.cleanupReplacedOutputs()
        graph.watchSync.cleanupReplacedOutputs()
        assertTrue(graph.db.dao().outputsForJob(oldId).isEmpty())
        assertTrue(graph.db.dao().replacedJobsAwaitingCleanup().isEmpty())
        assertEquals(listOf(201L), media.rows.keys.toList())
        assertTrue(media.deleted.isEmpty())
    }

    @Test fun failedNewAnalysisNeverDeletesPreviousPng() = runBlocking {
        val oldId = graph.db.dao().insertJob(job("old"))
        media.rows[101] = Metadata(context.packageName, "Pictures/Watch AI/", "WA_old.png")
        graph.db.dao().insertOutput(output(oldId, 1, 101, "WA_old.png"))
        graph.db.dao().insertJob(job("fresh").copy(status = JobStatus.ERROR, replacesJobId = oldId))
        graph.watchSync.cleanupReplacedOutputs()
        assertTrue(media.rows.containsKey(101))
        assertFalse(graph.db.dao().getJob(oldId)!!.hidden)
        assertEquals(1, graph.db.dao().outputsForJob(oldId).size)
        assertTrue(media.deleted.isEmpty())
    }

    private fun job(identity: String) = PhotoJob(uri = "content://media/external_primary/images/media/100", createdAt = 10,
        sessionId = 1, displayName = "camera.jpg", identity = identity, mediaId = 100,
        volume = "external_primary", capturedAt = 10, size = 1000, status = JobStatus.DONE)

    private fun output(jobId: Long, ordinal: Int, mediaId: Long, name: String) = OutputCard(jobId = jobId, ordinal = ordinal,
        questionNumber = "32", questionPage = ordinal, title = "Вопрос", uri = "content://media/external_primary/images/media/$mediaId", displayName = name)

    private data class Metadata(val owner: String, val path: String, val name: String)

    private class TestMediaProvider : ContentProvider() {
        val rows = linkedMapOf<Long, Metadata>()
        val deleted = mutableListOf<Long>()
        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/png"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            val columns = projection ?: arrayOf(MediaStore.Images.Media._ID)
            return MatrixCursor(columns).apply {
                val id = uri.lastPathSegment?.toLongOrNull() ?: return@apply
                val value = rows[id] ?: return@apply
                addRow(columns.map { column -> when (column) {
                    MediaStore.Images.Media._ID -> id
                    MediaStore.Images.Media.OWNER_PACKAGE_NAME -> value.owner
                    MediaStore.Images.Media.RELATIVE_PATH -> value.path
                    MediaStore.Images.Media.DISPLAY_NAME -> value.name
                    else -> null
                } })
            }
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            val id = uri.lastPathSegment?.toLongOrNull() ?: return 0
            val value = rows[id] ?: return 0
            // Require the production conditional delete; an unqualified deletion is rejected.
            if (selection == null || selectionArgs?.toList() != listOf(value.owner, value.path, value.name)) return 0
            rows.remove(id)
            deleted += id
            return 1
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
