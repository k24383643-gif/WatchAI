package com.watchai.app.renderer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.text.Layout
import com.watchai.app.gemini.AnalysisResult
import com.watchai.app.gemini.TaskCard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.hypot

/** Native Skia/StaticLayout tests, not mocked character-count approximations. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WatchCardRendererLocalTest {
    @Test fun longRussianAnswerAndMathSurviveMeasuredPagination() {
        val source = (1..32).joinToString("\n") {
            "Шаг $it: для каждого x ∈ ℝ верно x² ≥ 0, а если x ≠ 0, то x² > 0."
        }
        val engine = TextLayoutEngine()
        val paint = engine.paint(44f, Color.WHITE)
        var remaining = engine.prepare(source)
        val restored = StringBuilder()
        var pages = 0
        while (remaining.isNotEmpty()) {
            val piece = engine.takePage(remaining, paint, 740, 394)
            assertTrue(piece.layout.height <= 394)
            assertTrue(piece.text.isNotEmpty())
            assertTrue(piece.remaining.length < remaining.length)
            restored.append(piece.text)
            remaining = piece.remaining
            pages++
        }
        fun compact(value: String) = value.replace("\u200B", "").replace(Regex("\\s+"), "")
        assertEquals(compact(source), compact(restored.toString()))
        assertTrue("Длинный ответ должен требовать несколько страниц", pages > 3)
    }

    @Test fun titleIsMeasuredAndVisiblyAbbreviatedInsteadOfClipped() {
        val engine = TextLayoutEngine()
        val fullTitle = "Теорема об устойчивости знака непрерывной функции. ".repeat(20)
        val title = engine.title(fullTitle,
            engine.paint(46f, Color.WHITE, true), 680, 176)
        assertTrue(title.height <= 176)
        assertTrue(title.text.endsWith("…"))
        assertTrue(title.text.startsWith("Теорема"))
        assertTrue("Многословный заголовок должен заканчиваться целым словом",
            fullTitle.startsWith(title.text.toString().removeSuffix("…") + " "))
    }

    @Test fun standardTheoremTitleIsFullyVisibleWithoutDuplicatingItInTheBody() {
        val engine = TextLayoutEngine()
        val fullTitle = "№ 32. Теорема об устойчивости знака непрерывной функции"
        val title = engine.title(fullTitle, engine.paint(42f, Color.WHITE, true), 700, 176)
        assertEquals(fullTitle, title.text.toString())
        assertTrue(title.height <= 176)
    }

    @Test fun severalQuestionsKeepIndependentPageNumbersAndCircularTextBounds() = runBlocking {
        val output = mutableListOf<Pair<String, Int>>()
        val total = WatchCardRenderer().forEachPage(result(listOf(
            card("32", "Определение непрерывной функции", "Непрерывность означает, что предел функции равен её значению. ".repeat(10)),
            card("33", "Знак квадрата", "Для любого x ∈ ℝ имеем x² ≥ 0."),
        )), 30) { page ->
            output += page.questionNumber to page.questionPage
            assertEquals(1080, page.bitmap.width)
            assertEquals(1080, page.bitmap.height)
            assertCircularTextBounds(page.bitmap)
        }
        assertEquals(output.size, total)
        assertTrue(output.count { it.first == "32" } > 1)
        assertEquals("32" to 1, output.first())
        assertEquals("33" to 1, output.last())
        val firstQuestion = output.filter { it.first == "32" }.map { it.second }
        assertEquals((1..firstQuestion.size).toList(), firstQuestion)
    }

    @Test fun uncertainLongTitlesAndFootnotesStayInTheCircle() = runBlocking {
        WatchCardRenderer().forEachPage(result(listOf(
            card("123", "Длинное название теоремы. ".repeat(20), "Условие необходимо проверить.").copy(confidence = "low"),
        )), 10) { assertCircularTextBounds(it.bitmap) }
        Unit
    }

    @Test fun limitIsRejectedBeforeAnyPartialResultIsSaved() = runBlocking {
        var writes = 0
        try {
            WatchCardRenderer().forEachPage(result(listOf(card("1", "Вопрос", "Большой ответ с формулами. ".repeat(100)))), 1) {
                writes++
            }
            fail("Лимит должен завершать обработку явной ошибкой")
        } catch (expected: CardLayoutException) {
            assertTrue(expected.message.orEmpty().contains("Текст не был обрезан"))
        }
        assertEquals(0, writes)
    }

    @Test fun streamingReleasesEachBitmapAfterSaving() = runBlocking {
        val retained = mutableListOf<Bitmap>()
        WatchCardRenderer().forEachPage(result(listOf(card("1", "Вопрос", "Ответ"))), 5) {
            assertFalse(it.bitmap.isRecycled)
            retained += it.bitmap
        }
        assertTrue(retained.all { it.isRecycled })
    }

    @Test fun noTasksProducesNoImages() {
        assertTrue(WatchCardRenderer().render(AnalysisResult("", false, emptyList(), "Заданий нет"), 10).isEmpty())
    }

    @Test fun shortTheoremAndItsWholeImportantBlockFitTogetherAtReadableSize() {
        val answer = "Если функция f(x) непрерывна в точке a и f(a) ≠ 0, то существует окрестность точки a, в которой функция сохраняет свой знак."
        val task = card("32", "Теорема об устойчивости знака непрерывной функции", answer)
        val plain = WatchCardRenderer().render(result(listOf(task)), 10)
        val highlighted = WatchCardRenderer().render(result(listOf(task.copy(
            important = "f(a) > 0 ⇒ f(x) > 0\nf(a) < 0 ⇒ f(x) < 0\nпри |x − a| < δ, δ > 0.",
        ))), 10)
        try {
            assertEquals(1, plain.size)
            assertEquals("Компактный заголовок оставляет место и условию, и всем формулам", 1, highlighted.size)
            assertCircularTextBounds(highlighted.single().bitmap)
        } finally {
            plain.forEach { it.bitmap.recycle() }
            highlighted.forEach { it.bitmap.recycle() }
        }
    }

    @Test fun ordinaryParagraphsAreLeftAlignedAndHaveNoAutomaticHyphenation() {
        val engine = TextLayoutEngine()
        val layout = engine.layout("Читаемое объяснение без прыгающих строк. ".repeat(3), engine.paint(44f, Color.WHITE), 740)
        assertEquals(Layout.Alignment.ALIGN_NORMAL, layout.alignment)
        (0 until layout.lineCount).forEach { assertEquals(0f, layout.getLineLeft(it), .01f) }
    }

    @Test fun longQuestionInstructionDoesNotConsumeAnswerPagesOrDuplicateItsNumber() {
        val title = "Упражнение 17. " + "Выберите правильные формы и объясните каждое сочетание. ".repeat(30)
        val pages = WatchCardRenderer().render(result(listOf(card("17", title, "1. Трое учеников.\n2. Пять тетрадей."))), 10)
        try {
            assertEquals("Полная инструкция остаётся в истории, карточка содержит ответ", 1, pages.size)
            assertCircularTextBounds(pages.single().bitmap)
        } finally { pages.forEach { it.bitmap.recycle() } }
    }

    @Test fun titleThatAlreadyNamesItsQuestionDoesNotGetAnotherNumberPrefix() {
        val title = "Упражнение 17. Формы числительных"
        val withNumber = WatchCardRenderer().render(result(listOf(card("17", title, "Трое учеников."))), 10)
        val withoutNumber = WatchCardRenderer().render(result(listOf(card("", title, "Трое учеников."))), 10)
        try {
            val pixels = IntArray(1080 * 1080)
            val reference = IntArray(pixels.size)
            withNumber.single().bitmap.getPixels(pixels, 0, 1080, 0, 0, 1080, 1080)
            withoutNumber.single().bitmap.getPixels(reference, 0, 1080, 0, 0, 1080, 1080)
            assertTrue("Номер уже присутствует в заголовке", pixels.contentEquals(reference))
        } finally { (withNumber + withoutNumber).forEach { it.bitmap.recycle() } }
    }

    @Test fun paginationNeverCutsAnOrdinaryWordAcrossPages() {
        val engine = TextLayoutEngine()
        val words = listOf("существительное", "обозначает", "падежную", "форму", "числительного")
        val source = (1..40).joinToString(" ") { words.joinToString(" ") }
        val pages = engine.paginate(engine.prepare(source), engine.paint(44f, Color.WHITE), 740, 500)
        assertTrue(pages.size > 2)
        pages.forEach { page ->
            page.text.split(Regex("\\s+")).forEach { word -> assertTrue("Часть слова без знака переноса: $word", word in words) }
        }
        assertEquals(source.replace(" ", ""), pages.joinToString("") { it.text }.replace(Regex("\\s+"), ""))
    }

    @Test fun numberedAnswersStayWholeWhenEachFitsOnOnePage() {
        val engine = TextLayoutEngine()
        val items = (1..12).map { "$it. Правильная форма — двое друзей. Объяснение: собирательное числительное обозначает лиц мужского пола" }
        val pages = engine.paginate(items.joinToString("\n"), engine.paint(44f, Color.WHITE), 740, 500)
        items.forEach { item -> assertEquals("Пункт $item не должен разрываться между страницами", 1, pages.flatMap { it.text.lines() }.count { it == item }) }
    }

    @Test fun oneLineFinalTailIsBalancedWithoutLosingWords() {
        val engine = TextLayoutEngine()
        val paint = engine.paint(44f, Color.WHITE)
        var count = 1
        while (engine.layout("Объяснение ".repeat(count), paint, 740).height <= 500) count++
        val source = "Объяснение ".repeat(count).trim()
        val pages = engine.paginate(source, paint, 740, 500)
        assertEquals(2, pages.size)
        assertTrue("Последняя страница должна содержать полноценный фрагмент", pages.last().layout.height >= 200)
        assertEquals(source.replace(" ", ""), pages.joinToString("") { it.text }.replace(Regex("\\s+"), ""))
    }

    @Test fun shortAndLongAnswersStartAtTheSameBaseline() {
        val renderer = WatchCardRenderer()
        val short = renderer.render(result(listOf(card("1", "Квадрат числа", "Для x ∈ ℝ имеем x² ≥ 0."))), 10)
        val long = renderer.render(result(listOf(card("1", "Квадрат числа", "Для x ∈ ℝ имеем x² ≥ 0. ".repeat(8)))), 10)
        fun firstBodyRow(bitmap: Bitmap): Int = (280..839).first { y -> (170..909).any { x -> bitmap.getPixel(x, y) == Color.WHITE } }
        try { assertEquals(firstBodyRow(short.first().bitmap), firstBodyRow(long.first().bitmap)) }
        finally { (short + long).forEach { it.bitmap.recycle() } }
    }

    @Test fun repeatedImportantConclusionDoesNotCreateAnotherPage() {
        val answer = "Для любого действительного x выполняется x² ≥ 0."
        val plain = WatchCardRenderer().render(result(listOf(card("1", "Знак квадрата", answer))), 10)
        val duplicate = WatchCardRenderer().render(result(listOf(card("1", "Знак квадрата", answer).copy(important = "x² ≥ 0."))), 10)
        try {
            assertEquals(plain.size, duplicate.size)
            val pixels = IntArray(1080 * 1080)
            val other = IntArray(pixels.size)
            plain.single().bitmap.getPixels(pixels, 0, 1080, 0, 0, 1080, 1080)
            duplicate.single().bitmap.getPixels(other, 0, 1080, 0, 0, 1080, 1080)
            assertTrue(pixels.contentEquals(other))
        } finally { (plain + duplicate).forEach { it.bitmap.recycle() } }
    }

    @Test fun longFormulaKeepsEveryOperatorAndHasNoOperatorOnlyPage() {
        val engine = TextLayoutEngine()
        val source = (1..40).joinToString("+") { "a$it²" } + "=0"
        val pages = engine.paginate(engine.prepare(source), engine.paint(44f, Color.WHITE), 740, 180)
        val restored = pages.joinToString("") { it.text }.replace("\u200B", "").replace(Regex("\\s+"), "")
        assertEquals(source, restored)
        pages.forEach { page ->
            assertTrue(page.text.replace("\u200B", "").any(Char::isLetterOrDigit))
            assertFalse(page.text.trimEnd().trimEnd('\u200B').last() in "+−=≠≤≥⇒→")
        }
    }

    @Test fun genericGrammarFixtureProducesInspectablePngFiles() {
        val output = File("../.tooling/layout-review/generic").apply { mkdirs() }
        val pages = WatchCardRenderer().render(result(listOf(card("17", "Упражнение 17. Формы числительных", listOf(
            "1. Двое учеников — собирательное числительное сочетается с названием лиц мужского пола.",
            "2. Три тетради — с существительными женского рода используется количественное числительное.",
            "3. С двумя друзьями — в творительном падеже употребляется форма «двумя».",
            "4. Обе книги — форма «обе» сочетается с существительными женского рода.",
        ).joinToString("\n")))), 10)
        try {
            pages.forEachIndexed { index, page ->
                File(output, "grammar_${index + 1}.png").outputStream().use { assertTrue(page.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                assertCircularTextBounds(page.bitmap)
            }
        } finally { pages.forEach { it.bitmap.recycle() } }
    }

    @Test fun manualProvenanceAppearsOnEveryPageWithoutMovingOrCoveringTheAnswer() {
        val source = result(listOf(card("9", "Проверка решения", "Ответ содержит все условия и основные шаги. ".repeat(10)).copy(confidence = "low")))
        val automatic = WatchCardRenderer().render(source, 10)
        val manual = WatchCardRenderer().render(source, 10, provenanceFooter = "Исправлено вручную")
        try {
            assertEquals(automatic.size, manual.size)
            automatic.indices.forEach { index ->
                val originalPixels = IntArray(1080 * 912)
                val manualPixels = IntArray(originalPixels.size)
                automatic[index].bitmap.getPixels(originalPixels, 0, 1080, 0, 0, 1080, 912)
                manual[index].bitmap.getPixels(manualPixels, 0, 1080, 0, 0, 1080, 912)
                assertTrue("Метка не должна влиять на заголовок, ответ, формулы и номер части", originalPixels.contentEquals(manualPixels))
                var labelPixels = 0
                for (y in 912..949) for (x in 290..789) {
                    if (manual[index].bitmap.getPixel(x, y) == Color.rgb(188, 216, 255)) labelPixels++
                }
                assertTrue("Реальная метка должна быть нарисована на каждой странице", labelPixels > 100)
                assertCircularTextBounds(manual[index].bitmap)
            }
        } finally { (automatic + manual).forEach { it.bitmap.recycle() } }
    }

    @Test fun seventeenConciseGenericAnswersNeedOnlyTwoOrThreeReadablePages() = runBlocking {
        val phrases = listOf("Две тетради.", "Трое школьников.", "Пять страниц.", "Обе двери.",
            "Два стола.", "С тремя сёстрами.", "О четырёх городах.", "Пятеро ребят.",
            "У двух домов.", "По обеим дорогам.", "Двор с двумя выходами.", "Три девочки.",
            "Четыре спортсменки.", "Шестеро студентов.", "Встретиться с двумя коллегами.",
            "Обе задачи решены.", "У трёх станций.")
        val answer = phrases.mapIndexed { index, text -> "${index + 1}. $text" }.joinToString("\n")
        val engine = TextLayoutEngine()
        val fragments = engine.paginate(answer, engine.paint(44f, Color.WHITE), 740, 490)
        assertTrue(fragments.size in 2..3)
        answer.lines().forEach { item ->
            assertEquals("Каждый краткий пункт должен оставаться целым", 1, fragments.flatMap { it.text.lines() }.count { it == item })
        }
        val output = File("../.tooling/layout-review/curated-generic").apply { mkdirs() }
        var count = 0
        WatchCardRenderer().forEachPage(result(listOf(card("9", "Проверенные формы ответа", answer))), 10,
            provenanceFooter = "Исправлено вручную") { page ->
            count++
            File(output, "card-${count.toString().padStart(2, '0')}.png").outputStream().use {
                assertTrue(page.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            assertCircularTextBounds(page.bitmap)
        }
        assertTrue("17 кратких ответов должны занимать 2–3 страницы", count in 2..3)
    }

    @Test fun demoProducesRealInspectablePngFiles() {
        val output = File("build/outputs/watchai").apply { mkdirs() }
        val pages = WatchCardRenderer().renderDemo()
        assertTrue(pages.isNotEmpty())
        try {
            pages.forEachIndexed { index, page ->
                val target = File(output, "demo_${(index + 1).toString().padStart(2, '0')}.png")
                target.outputStream().use { assertTrue(page.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                if (index == 0) target.copyTo(File(output, "demo.png"), overwrite = true)
                assertTrue(target.length() > 10_000)
                val decoded = BitmapFactory.decodeFile(target.absolutePath)
                assertEquals(1080, decoded.width)
                assertEquals(1080, decoded.height)
                decoded.recycle()
                assertCircularTextBounds(page.bitmap)
            }
        } finally {
            pages.forEach { it.bitmap.recycle() }
        }
    }

    private fun assertCircularTextBounds(bitmap: Bitmap) {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        var textPixels = 0
        pixels.forEachIndexed { offset, color ->
            if (color == Color.WHITE || color == Color.rgb(188, 216, 255)) {
                textPixels++
                val x = offset % bitmap.width
                val y = offset / bitmap.width
                assertTrue("Текст ($x, $y) выходит за безопасную область",
                    hypot((x - 540).toDouble(), (y - 540).toDouble()) <= WatchCardRenderer.SAFE_RADIUS + 1)
            }
        }
        assertTrue("Тест обязан проверять реально нарисованный текст", textPixels > 500)
    }

    private fun card(number: String, title: String, answer: String) = TaskCard(number, title, answer, "", "high")
    private fun result(cards: List<TaskCard>) = AnalysisResult("Математика", true, cards, "")
}
