package com.watchai.app

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.watchai.app.database.JobStatus
import com.watchai.app.gemini.GeminiResponseParser
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit audit of a user-selected historical photo. Normal test runs make no request. */
@RunWith(AndroidJUnit4::class)
class QualityReprocessInstrumentedTest {
    @Test fun selectedPhotoIsSolvedAgainWithANewImmutableBatch() = runBlocking(Dispatchers.IO) {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Requires explicit watchai_reprocess=true", arguments.getString("watchai_reprocess") == "true")
        val selectedId = arguments.getString("job_id")?.toLongOrNull()
        assumeTrue("Provide the explicitly selected history job_id", selectedId != null && selectedId > 0)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val graph = context.graph
        val original = requireNotNull(graph.db.dao().getJob(requireNotNull(selectedId)))
        assumeTrue("Select a completed real photograph", original.status == JobStatus.DONE && original.volume != "local" && !original.hidden)
        assumeTrue("Turn Watch AI OFF before the audit", !graph.settings.current().enabled)
        assumeTrue("Do not resume unrelated pending photographs",
            graph.db.dao().unfinished().all { it.replacesJobId == original.id })
        arguments.getString("model")?.let { model ->
            require(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,119}").matches(model))
            graph.settings.update { it.copy(model = model, accurate = true, apiStatus = "Модель не проверена") }
        }
        val oldOutputUris = graph.db.dao().outputsForJob(original.id).map { it.uri }
        val originalBatch = graph.db.dao().getTransfer(original.id)?.batchId
        try {
            assertTrue(graph.mode.setEnabled(true))
            val revisedId = graph.queue.reprocess(original.id)
            assertNotEquals(original.id, revisedId)
            assertEquals("Repeated tap must reuse the pending revision", revisedId, graph.queue.reprocess(original.id))
            val deadline = SystemClock.elapsedRealtime() + 300_000
            var finished = false
            while (SystemClock.elapsedRealtime() < deadline) {
                val current = requireNotNull(graph.db.dao().getJob(revisedId))
                assertTrue("Reprocessing failed: ${current.error.orEmpty().take(300)}", current.status != JobStatus.ERROR)
                if (arguments.getString("fail_fast") == "true") {
                    assertTrue("Live service error: ${current.error.orEmpty().take(300)}", current.error.isNullOrBlank())
                }
                if (current.status == JobStatus.DONE) { finished = true; break }
                delay(1_000)
            }
            assertTrue("Reprocessing did not complete within 300 seconds", finished)
            val revised = requireNotNull(graph.db.dao().getJob(revisedId))
            val result = GeminiResponseParser.parse(requireNotNull(revised.resultJson))
            assertTrue(result.hasTasks)
            assertTrue("Previous history must retire only after success", requireNotNull(graph.db.dao().getJob(original.id)).hidden)
            val outputs = graph.db.dao().outputsForJob(revisedId)
            assertTrue(outputs.isNotEmpty())
            assertTrue("Fresh rendering must not reuse old gallery files", outputs.none { it.uri in oldOutputUris })
            val transfer = graph.db.dao().getTransfer(revisedId)
            if (graph.settings.current().directWatchSync) {
                assertTrue(transfer != null)
                assertNotEquals("Immutable Wear batches require a new ID", originalBatch, transfer?.batchId)
            }
            val export = buildJsonObject {
                put("job_id", revisedId)
                put("replaces_job_id", original.id)
                put("model", graph.settings.current().model)
                put("accurate", graph.settings.current().accurate)
                put("analysis", GeminiResponseParser.json.parseToJsonElement(requireNotNull(revised.resultJson)))
                put("outputs", buildJsonArray { outputs.forEach { output -> add(buildJsonObject {
                    put("ordinal", output.ordinal)
                    put("uri", output.uri)
                    put("display_name", output.displayName)
                }) } })
            }
            // Private cache only. Never print the original image, answer text, credentials or URI.
            File(context.cacheDir, "reprocess-review.json").writeText(export.toString(), Charsets.UTF_8)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putString("watchai_review", "job=$revisedId cards=${outputs.size} structured_tasks=${result.cards.size}")
            })
        } finally {
            graph.mode.setEnabled(false)
        }
    }
}
