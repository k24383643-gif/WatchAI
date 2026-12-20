package com.watchai.app

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.watchai.app.database.JobStatus
import com.watchai.app.database.PhotoJob
import com.watchai.app.gemini.GeminiResponseParser
import com.watchai.app.storage.ImageSaver
import com.watchai.app.util.Permissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Explicitly opt-in integration audit. Uses the key already stored by the application, never reads
 * it into the test and never supplies a replacement client or enqueues work itself. The generated
 * source and completed results remain in the gallery/history for review after the test.
 *
 * Run this class alone with instrumentation argument `watchai_live=true`. Ordinary instrumentation
 * runs skip it without changing mode/settings, creating images or making an API request.
 */
@RunWith(AndroidJUnit4::class)
class LivePipelineInstrumentedTest {
    @Test
    fun generatedCameraImageIsObservedAnalyzedAndPublished() = runBlocking(Dispatchers.IO) {
        assumeTrue("Live Gemini audit requires explicit watchai_live=true",
            InstrumentationRegistry.getArguments().getString("watchai_live") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val graph = context.graph
        val before = graph.settings.current()
        assumeTrue("Turn Watch AI OFF before running the live audit", !before.enabled)
        assumeTrue("Full photo access is required", Permissions.hasFullPhotoAccess(context))
        assumeTrue("Enter a Gemini key in the application first", graph.keys.hasKey())
        // Enabling the real mode also resumes its queue. Do not upload any unrelated pending photo.
        assumeTrue("Finish or clear outstanding jobs before the live audit", graph.db.dao().unfinished().isEmpty())
        val networks = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = networks.getNetworkCapabilities(networks.activeNetwork)
        assumeTrue("A validated network allowed by the current settings is required",
            capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                (before.mobileData || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)))

        try {
            // Limit discovery to the ordinary camera folder during this bounded audit. Keep the
            // user's model, network policy, key, notification and watch-delivery settings intact.
            graph.settings.update { it.copy(camera = true, screenshots = false, otherFolders = "", maxCards = maxOf(8, it.maxCards)) }
            assertTrue("Production mode did not enable", graph.mode.setEnabled(true))
            val source = createCameraSheet(context.contentResolver)
            val job = awaitCompletedJob(graph, source)
            assertNotNull("Completed job has no structured result", job.resultJson)
            val analysis = GeminiResponseParser.parse(requireNotNull(job.resultJson))
            assertTrue("Gemini did not find the generated tasks", analysis.hasTasks)
            assertTrue("Expected at least two separately recognized tasks", analysis.cards.size >= 2)
            val numbered = analysis.cards.associateBy { Regex("\\d+").find(it.questionNumber)?.value }
            assertTrue("Task 1 was not preserved independently", numbered.containsKey("1"))
            assertTrue("Task 2 was not preserved independently", numbered.containsKey("2"))
            assertTrue("Equation answer does not contain the expected solution",
                Regex("(?<!\\d)3(?!\\d)").containsMatchIn(numbered.getValue("1").answer))
            assertTrue("Rectangle answer does not contain the expected area",
                Regex("(?<!\\d)12(?!\\d)").containsMatchIn(numbered.getValue("2").answer))

            val outputs = graph.db.dao().outputsForJob(job.id)
            assertTrue("Expected at least two published cards", outputs.size >= 2)
            assertEquals("Card order must be continuous", (1..outputs.size).toList(), outputs.map { it.ordinal })
            assertEquals("Output URIs must be unique", outputs.size, outputs.map { it.uri }.distinct().size)
            assertTrue("Both task numbers must survive rendering",
                outputs.mapNotNull { Regex("\\d+").find(it.questionNumber)?.value }.toSet().containsAll(setOf("1", "2")))
            for (output in outputs) {
                val uri = Uri.parse(output.uri)
                context.contentResolver.query(uri, arrayOf(MediaStore.Images.Media.MIME_TYPE,
                    MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.IS_PENDING,
                    MediaStore.Images.Media.SIZE), null, null, null)!!.use { cursor ->
                    assertTrue("Saved PNG disappeared from MediaStore", cursor.moveToFirst())
                    assertEquals("image/png", cursor.getString(0))
                    assertEquals(ImageSaver.ALBUM_PATH, cursor.getString(1))
                    assertEquals("PNG must be published", 0, cursor.getInt(2))
                    assertTrue("PNG must contain bytes", cursor.getLong(3) > 8)
                }
                context.contentResolver.openInputStream(uri)!!.use { stream ->
                    val signature = ByteArray(8)
                    var read = 0
                    while (read < signature.size) {
                        val count = stream.read(signature, read, signature.size - read)
                        if (count < 0) break
                        read += count
                    }
                    assertTrue("File is not a complete PNG header", read == 8 && signature.contentEquals(
                        byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)))
                }
                val decoded = context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it) }
                assertNotNull("Published PNG must decode", decoded)
                try {
                    assertEquals(1080, decoded!!.width)
                    assertEquals(1080, decoded.height)
                } finally {
                    decoded?.recycle()
                }
            }

            // Exercise a repeated real discovery scan after completion, without inserting/enqueuing
            // a job manually. It must neither duplicate the source nor publish more output files.
            graph.observer.scan()
            delay(1_500)
            assertEquals("Repeated discovery duplicated the job", 1, matchingJobIds(graph, source).size)
            assertEquals("Repeated discovery duplicated output cards", outputs.map { it.uri },
                graph.db.dao().outputsForJob(job.id).map { it.uri })
        } finally {
            // Leave the public test evidence in place but never leave automatic uploads enabled.
            graph.mode.setEnabled(false)
            graph.settings.update { it.copy(camera = before.camera, screenshots = before.screenshots,
                otherFolders = before.otherFolders, maxCards = before.maxCards) }
        }
    }

    private suspend fun awaitCompletedJob(graph: AppGraph, source: Uri): PhotoJob {
        val deadline = SystemClock.elapsedRealtime() + 240_000
        var lastStatus = "NOT_DISCOVERED"
        var lastId = 0L
        while (SystemClock.elapsedRealtime() < deadline) {
            val ids = matchingJobIds(graph, source)
            assertTrue("Observer inserted duplicate source jobs", ids.size <= 1)
            val job = ids.singleOrNull()?.let { graph.db.dao().getJob(it) }
            if (job != null) {
                lastId = job.id
                lastStatus = job.status
                if (job.status == JobStatus.DONE) return job
                assertTrue("Live audit ended before completion: job=${job.id}, status=${job.status}, error=${job.error?.take(300)}",
                    job.status !in setOf(JobStatus.ERROR, JobStatus.SKIPPED, JobStatus.PAUSED))
            }
            delay(1_000)
        }
        // Deliberately do not print response JSON, source bytes, settings or the stored key.
        throw AssertionError("Live audit timed out after 240 seconds: job=$lastId, status=$lastStatus")
    }

    private fun matchingJobIds(graph: AppGraph, source: Uri): List<Long> =
        graph.db.openHelper.readableDatabase.query("SELECT id FROM photo_jobs WHERE uri=?", arrayOf(source.toString())).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }

    private fun createCameraSheet(resolver: android.content.ContentResolver): Uri {
        val now = System.currentTimeMillis()
        val bitmap = Bitmap.createBitmap(1800, 1800, Bitmap.Config.ARGB_8888)
        var source: Uri? = null
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 72f
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            }
            fun line(text: String, y: Float, bold: Boolean = false, size: Float = 72f) {
                paint.textSize = size
                paint.typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
                check(paint.measureText(text) <= 1560f) { "Generated test line exceeds its safe width" }
                canvas.drawText(text, 120f, y, paint)
            }
            line("МАТЕМАТИКА", 170f, bold = true, size = 88f)
            line("Два отдельных задания", 300f)
            line("1. Решите уравнение:", 540f, bold = true)
            line("x + 2 = 5", 690f, size = 108f)
            line("2. Найдите площадь", 990f, bold = true)
            line("прямоугольника.", 1100f, bold = true)
            line("Длина 3 см, ширина 4 см.", 1250f)
            line("Запишите оба ответа отдельно.", 1530f)
            source = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "WATCHAI_LIVE_TEST_$now.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera/")
                    put(MediaStore.Images.Media.DATE_TAKEN, now)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }) ?: throw AssertionError("Could not create the generated camera test image")
            resolver.openOutputStream(source, "w")!!.use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 96, stream)) { "Could not encode the generated test sheet" }
            }
            assertEquals("Could not publish generated test image", 1, resolver.update(source, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null))
            return source
        } catch (failure: Throwable) {
            // A failed write is not reviewable evidence and must not leave a pending broken file.
            source?.let { runCatching { resolver.delete(it, null, null) } }
            throw failure
        } finally {
            bitmap.recycle()
        }
    }
}
