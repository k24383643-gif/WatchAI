package com.watchai.app

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.watchai.app.database.JobStatus
import com.watchai.app.database.WearTransferStatus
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

/** Explicit local correction of a selected history entry. Never embeds a private answer or key. */
@RunWith(AndroidJUnit4::class)
class ManualAnswerCorrectionInstrumentedTest {
    @Test fun selectedAnswerIsLocallyReplacedAndDelivered() = runBlocking(Dispatchers.IO) {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("watchai_manual_edit") == "true")
        val selectedId = arguments.getString("job_id")?.toLongOrNull()
        assumeTrue(selectedId != null && selectedId > 0)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val graph = context.graph
        assumeTrue("Turn Watch AI OFF before this local audit", !graph.settings.current().enabled)
        val source = File(context.cacheDir, "manual-answer.json")
        assumeTrue("Explicitly provide the reviewed JSON in private app cache", source.isFile)
        require(source.length() in 1..1_000_000)
        val result = GeminiResponseParser.parse(source.readText(Charsets.UTF_8))
        require(result.hasTasks)
        val original = requireNotNull(graph.db.dao().getJob(requireNotNull(selectedId)))
        assumeTrue(!original.hidden && original.status == JobStatus.DONE)
        val previousUris = graph.db.dao().outputsForJob(original.id).map { it.uri }
        val previousBatch = graph.db.dao().getTransfer(original.id)?.batchId
        arguments.getString("model")?.let { model ->
            require(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,119}").matches(model))
            graph.settings.update { it.copy(model = model, accurate = true, apiStatus = "Модель не проверена") }
        }
        val freshId = graph.queue.saveEditedAnswer(original.id, result)
        assertNotEquals(original.id, freshId)
        val deadline = SystemClock.elapsedRealtime() + 180_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val job = requireNotNull(graph.db.dao().getJob(freshId))
            assertTrue("Local correction failed: ${job.error.orEmpty().take(300)}", job.status != JobStatus.ERROR)
            val delivered = graph.db.dao().getTransfer(freshId)?.status == WearTransferStatus.DELIVERED
            if (job.status == JobStatus.DONE && (arguments.getString("require_watch") != "true" || delivered)) break
            delay(1_000)
        }
        val fresh = requireNotNull(graph.db.dao().getJob(freshId))
        assertEquals(JobStatus.DONE, fresh.status)
        assertEquals("MANUAL", fresh.answerOrigin)
        assertEquals(result, GeminiResponseParser.parse(requireNotNull(fresh.resultJson)))
        assertEquals(original.uri, fresh.uri)
        assertTrue(requireNotNull(graph.db.dao().getJob(original.id)).hidden)
        val outputs = graph.db.dao().outputsForJob(freshId)
        assertTrue(outputs.isNotEmpty())
        assertTrue(outputs.none { it.uri in previousUris })
        val transfer = graph.db.dao().getTransfer(freshId)
        if (graph.settings.current().directWatchSync) {
            assertTrue(transfer != null)
            assertNotEquals(previousBatch, transfer?.batchId)
        }
        if (arguments.getString("require_watch") == "true") assertEquals(WearTransferStatus.DELIVERED, transfer?.status)
        assertTrue("Local edits must leave automatic uploads OFF", !graph.settings.current().enabled)
        val export = buildJsonObject {
            put("job_id", freshId)
            put("replaces_job_id", original.id)
            put("origin", fresh.answerOrigin)
            put("watch_status", transfer?.status.orEmpty())
            put("analysis", GeminiResponseParser.json.parseToJsonElement(requireNotNull(fresh.resultJson)))
            put("outputs", buildJsonArray { outputs.forEach { output -> add(buildJsonObject {
                put("ordinal", output.ordinal)
                put("uri", output.uri)
                put("display_name", output.displayName)
            }) } })
        }
        File(context.cacheDir, "manual-review.json").writeText(export.toString(), Charsets.UTF_8)
        source.delete()
        instrumentation.sendStatus(0, Bundle().apply {
            putString("watchai_correction", "job=$freshId cards=${outputs.size} origin=${fresh.answerOrigin} watch=${transfer?.status}")
        })
    }
}
