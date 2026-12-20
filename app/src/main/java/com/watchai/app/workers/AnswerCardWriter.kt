package com.watchai.app.workers

import com.watchai.app.AppGraph
import com.watchai.app.database.AnswerOrigin
import com.watchai.app.database.OutputCard
import com.watchai.app.database.PhotoJob
import com.watchai.app.gemini.AnalysisResult
import com.watchai.app.renderer.WatchCardRenderer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Shared publication path; a new revision's ID prevents reuse of its predecessor's PNG files. */
internal suspend fun writeAnswerCards(graph: AppGraph, job: PhotoJob, result: AnalysisResult): Int {
    val maxCards = graph.settings.current().maxCards
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(job.capturedAt))
    var ordinal = 0
    return withContext(Dispatchers.Default) {
        WatchCardRenderer().forEachPage(result, maxCards,
            provenanceFooter = if (job.answerOrigin == AnswerOrigin.MANUAL) "Исправлено вручную" else null) { page ->
            ensureActive()
            ordinal++
            val question = page.questionNumber.replace(Regex("[^\\p{L}\\p{N}_-]"), "").take(32).ifBlank { "X" }
            val name = "WA_${stamp}_J${job.id.toString().padStart(6, '0')}_C${ordinal.toString().padStart(3, '0')}_Q${question}_P${page.questionPage.toString().padStart(2, '0')}.png"
            withContext(Dispatchers.IO) {
                val uri = graph.saver.save(page.bitmap, name, job.createdAt + 1000 - ordinal).toString()
                graph.db.dao().insertOutput(OutputCard(jobId = job.id, ordinal = ordinal,
                    questionNumber = page.questionNumber, questionPage = page.questionPage,
                    title = page.title, uri = uri, displayName = name))
            }
        }
    }
}
