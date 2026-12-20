package com.watchai.app.renderer

import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.watchai.app.gemini.AnalysisResult
import com.watchai.app.gemini.TaskCard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.hypot

@RunWith(AndroidJUnit4::class)
class WatchCardRendererTest {
    @Test fun measuredPaginationPreservesRussianTextAndMath() {
        val engine = TextLayoutEngine()
        val source = (1..40).joinToString("\n") {
            "Шаг $it. Для любого x ∈ ℝ выполняется x² ≥ 0, а при x ≠ 0 справедливо x² > 0."
        }
        var remaining = engine.prepare(source)
        val restored = StringBuilder()
        val paint = engine.paint(44f, Color.WHITE)
        var pages = 0
        while (remaining.isNotEmpty()) {
            val fragment = engine.takePage(remaining, paint, 740, 394)
            assertTrue("Реальная высота строки не должна превышать страницу", fragment.layout.height <= 394)
            restored.append(fragment.text)
            remaining = fragment.remaining
            pages++
            assertTrue("Пагинация должна продвигаться", pages < 100)
        }
        fun compact(text: String) = text.replace("\u200B", "").replace(Regex("\\s+"), "")
        assertEquals(compact(source), compact(restored.toString()))
        assertTrue(pages > 3)
    }

    @Test fun allTextStaysInsideCircularViewportAndQuestionPagesRestart() = runBlocking {
        val result = result(listOf(
            card("32", "Длинное определение непрерывности", "Определение и формулы x² ≥ 0. ".repeat(28)),
            card("33", "Второй вопрос", "Для f(a) > 0 имеем f(x) > 0."),
        ))
        val pages = mutableListOf<Pair<String, Int>>()
        WatchCardRenderer().forEachPage(result, 30) { page ->
            pages += page.questionNumber to page.questionPage
            assertEquals(1080, page.bitmap.width)
            assertEquals(1080, page.bitmap.height)
            for (y in 0 until 1080) for (x in 0 until 1080) {
                if (hypot((x - 540).toDouble(), (y - 540).toDouble()) > WatchCardRenderer.SAFE_RADIUS + 1) {
                    val pixel = page.bitmap.getPixel(x, y)
                    assertTrue("Текст вышел за безопасный круг ($x, $y)",
                        pixel != Color.WHITE && pixel != Color.rgb(188, 216, 255))
                }
            }
        }
        assertTrue(pages.count { it.first == "32" } > 1)
        assertEquals("32" to 1, pages.first())
        assertEquals("33" to 1, pages.last())
    }

    @Test fun pageLimitFailsBeforePublishingAnyTruncatedResult() = runBlocking {
        var published = 0
        try {
            WatchCardRenderer().forEachPage(result(listOf(card("1", "Вопрос", "Длинный ответ с формулами. ".repeat(100)))), 1) {
                published++
            }
            fail("Должна быть явная ошибка лимита страниц")
        } catch (expected: CardLayoutException) {
            assertTrue(expected.message.orEmpty().contains("Текст не был обрезан"))
        }
        assertEquals(0, published)
    }

    @Test fun veryLongTitleIsVisiblyAbbreviatedAndFitsMeasuredBounds() {
        val engine = TextLayoutEngine()
        val title = engine.title("Теорема об устойчивости знака непрерывной функции. ".repeat(10),
            engine.paint(46f, Color.WHITE, true), 680, 176)
        assertTrue(title.height <= 176)
        assertTrue(title.text.endsWith("…"))
    }

    @Test fun pageBoundariesKeepRussianWordsWholeOnDevice() {
        val engine = TextLayoutEngine()
        val words = listOf("существительное", "обозначает", "падежную", "форму", "числительного")
        val source = (1..30).joinToString(" ") { words.joinToString(" ") }
        val pages = engine.paginate(source, engine.paint(44f, Color.WHITE), 740, 500)
        assertTrue(pages.size > 1)
        pages.forEach { page ->
            page.text.split(Regex("\\s+")).forEach { assertTrue("Слово разорвано между карточками: $it", it in words) }
            assertTrue(page.layout.height <= 500)
        }
        assertEquals(source.replace(" ", ""), pages.joinToString("") { it.text }.replace(Regex("\\s+"), ""))
    }

    @Test fun theoremAndRelatedConditionsFitOneCardOnDevice() {
        val pages = WatchCardRenderer().renderDemo()
        try { assertEquals("Все условия и обе формулы должны находиться рядом", 1, pages.size) }
        finally { pages.forEach { it.bitmap.recycle() } }
    }

    private fun card(number: String, title: String, answer: String) = TaskCard(number, title, answer, "", "high")
    private fun result(cards: List<TaskCard>) = AnalysisResult("Математика", true, cards, "")
}
