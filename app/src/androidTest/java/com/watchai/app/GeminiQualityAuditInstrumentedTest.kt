package com.watchai.app

import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.watchai.app.gemini.AnalysisResult
import com.watchai.app.gemini.GeminiResponseParser
import com.watchai.app.util.ImagePreparer
import com.watchai.app.util.Permissions
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in real image audit. Keeps candidate answers private and never publishes them to the watch. */
@RunWith(AndroidJUnit4::class)
class GeminiQualityAuditInstrumentedTest {
    @Test fun selectedImageProducesValidatedAccurateAnswer() = runBlocking(Dispatchers.IO) {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("watchai_quality_audit") == "true")
        val selectedId = arguments.getString("job_id")?.toLongOrNull()
        assumeTrue(selectedId != null && selectedId > 0)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val graph = context.graph
        assumeTrue(!graph.settings.current().enabled)
        assumeTrue("Do not resume other pending uploads", graph.db.dao().unfinished().isEmpty())
        val job = requireNotNull(graph.db.dao().getJob(requireNotNull(selectedId)))
        assumeTrue(job.uri.isNotBlank() && job.volume != "local")
        val model = requireNotNull(arguments.getString("model"))
        require(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,119}").matches(model))
        graph.settings.update { it.copy(model = model, accurate = true, apiStatus = "Модель не проверена") }
        try {
            assertTrue(graph.mode.setEnabled(true))
            val image = ImagePreparer(context).prepare(Uri.parse(job.uri))
            val result = withTimeout(360_000) {
                graph.gemini.analyze(graph.keys.read(), model, image, accurate = true, beforeSend = {
                    check(graph.settings.current().enabled) { "Режим выключен" }
                    check(Permissions.hasFullPhotoAccess(context)) { "Доступ к фотографии отозван" }
                })
            }
            assertTrue(result.hasTasks)
            File(context.cacheDir, "quality-audit.json").writeText(
                GeminiResponseParser.json.encodeToString(AnalysisResult.serializer(), result), Charsets.UTF_8)
            graph.settings.update { it.copy(apiStatus = "Подключён") }
            instrumentation.sendStatus(0, Bundle().apply { putString("watchai_quality_audit", "validated_tasks=${result.cards.size}; private cache only") })
        } finally {
            graph.mode.setEnabled(false)
        }
    }
}
