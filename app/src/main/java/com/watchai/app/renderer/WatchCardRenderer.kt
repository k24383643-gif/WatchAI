package com.watchai.app.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.StaticLayout
import android.text.Layout
import com.watchai.app.gemini.AnalysisResult
import com.watchai.app.gemini.TaskCard
import kotlin.math.hypot

data class RenderedPage(
    val questionNumber: String,
    val questionPage: Int,
    val title: String,
    val bitmap: Bitmap,
)

/** 1080px images whose complete text rectangles fit inside the watch's circular viewport. */
class WatchCardRenderer {
    private val engine = TextLayoutEngine()
    private val titlePaint = engine.paint(42f, Color.WHITE, bold = true)
    private val answerPaint = engine.paint(44f, Color.WHITE)
    private val importantPaint = engine.paint(44f, LIGHT_BLUE, bold = true)
    private val counterPaint = engine.paint(36f, LIGHT_BLUE, bold = true)
    private val notePaint = engine.paint(28f, LIGHT_BLUE)
    private val provenancePaint = engine.paint(26f, LIGHT_BLUE)

    private data class PagePlan(
        val card: TaskCard,
        val questionPage: Int,
        val heading: StaticLayout,
        val answer: StaticLayout?,
        val important: StaticLayout?,
        val bodyTop: Float,
        val questionPages: Int = 1,
        val importantPart: Int = 0,
        val importantParts: Int = 0,
    ) {
        val bodyHeight: Int get() = (answer?.height ?: 0) + (important?.let { it.height + BOX_PADDING * 2 } ?: 0) +
            if (answer != null && important != null) BLOCK_GAP else 0
    }

    fun render(result: AnalysisResult, maxCards: Int, provenanceFooter: String? = null): List<RenderedPage> {
        val plans = plan(result, maxCards)
        val rendered = mutableListOf<RenderedPage>()
        try {
            plans.forEachIndexed { index, page ->
                rendered += RenderedPage(page.card.questionNumber, page.questionPage, page.card.title,
                    draw(page, index + 1, plans.size, provenanceFooter))
            }
            return rendered
        } catch (error: Throwable) {
            rendered.forEach { it.bitmap.recycle() }
            throw error
        }
    }

    /** Saves a large set with only one bitmap resident. The bitmap is recycled after consume returns. */
    suspend fun forEachPage(result: AnalysisResult, maxCards: Int, provenanceFooter: String? = null,
        consume: suspend (RenderedPage) -> Unit): Int {
        val plans = plan(result, maxCards)
        plans.forEachIndexed { index, page ->
            val bitmap = draw(page, index + 1, plans.size, provenanceFooter)
            try {
                consume(RenderedPage(page.card.questionNumber, page.questionPage, page.card.title, bitmap))
            } finally {
                bitmap.recycle()
            }
        }
        return plans.size
    }

    private fun plan(result: AnalysisResult, maxCards: Int): List<PagePlan> {
        require(maxCards in 1..100) { "Максимум карточек должен быть от 1 до 100" }
        if (!result.hasTasks) return emptyList()
        if (result.cards.isEmpty()) throw CardLayoutException("ИИ сообщил о заданиях, но не вернул ответы")
        val plans = mutableListOf<PagePlan>()
        result.cards.forEach { task ->
            val heading = engine.title(questionTitle(task), titlePaint, TITLE_WIDTH, TITLE_HEIGHT)
            val bodyTop = TITLE_TOP + heading.height + HEADING_GAP
            val bodyHeight = (BODY_BOTTOM - bodyTop).toInt()
            // The full question is retained in history and image metadata. Repeating a long
            // instruction in the answer used to consume the first one or two watch pages.
            val answer = engine.prepare(task.answer)
            var important = engine.prepare(uniqueImportant(task.answer, task.important))
            if (answer.isBlank() && important.isBlank()) throw CardLayoutException("Ответ на задание пуст")
            val questionPlans = mutableListOf<PagePlan>()
            val answers = engine.paginate(answer, answerPaint, BODY_WIDTH, bodyHeight, maxCards)
            answers.forEach { fragment ->
                questionPlans += PagePlan(task, questionPlans.size + 1, heading, fragment.layout, null, bodyTop)
            }
            if (important.isNotEmpty() && questionPlans.isNotEmpty()) {
                val last = questionPlans.last()
                val available = bodyHeight - last.bodyHeight - BLOCK_GAP - BOX_PADDING * 2
                val whole = engine.layout(important, importantPaint, IMPORTANT_WIDTH)
                if (whole.height <= available) {
                    questionPlans[questionPlans.lastIndex] = last.copy(important = whole)
                    important = ""
                }
            }
            if (important.isNotEmpty()) {
                val importantPages = engine.paginate(important, importantPaint, IMPORTANT_WIDTH, bodyHeight - BOX_PADDING * 2, maxCards)
                importantPages.forEachIndexed { index, fragment ->
                    questionPlans += PagePlan(task, questionPlans.size + 1, heading, null, fragment.layout, bodyTop,
                        importantPart = index + 1, importantParts = importantPages.size)
                }
            }
            questionPlans.forEach { page ->
                if (plans.size >= maxCards) {
                    throw CardLayoutException("Ответ требует больше $maxCards карточек. Увеличьте лимит в настройках и повторите обработку. Текст не был обрезан.")
                }
                plans += page.copy(questionPages = questionPlans.size)
            }
        }
        return plans
    }

    fun renderDemo(): List<RenderedPage> = render(
        AnalysisResult(
            subject = "Математический анализ",
            hasTasks = true,
            cards = listOf(TaskCard(
                questionNumber = "32",
                title = "Теорема об устойчивости знака непрерывной функции",
                answer = "Если функция f(x) непрерывна в точке a и f(a) ≠ 0, то существует окрестность точки a, в которой функция сохраняет свой знак.",
                important = "f(a) > 0 ⇒ f(x) > 0\nf(a) < 0 ⇒ f(x) < 0\nпри |x − a| < δ, δ > 0.",
                confidence = "high",
            )),
            skipReason = "",
        ), maxCards = 20,
    )

    private fun questionTitle(card: TaskCard): String {
        val title = card.title.replace('\n', ' ').trim()
        if (card.questionNumber.isBlank()) return title
        val number = Regex.escape(card.questionNumber.trim())
        val alreadyNumbered = Regex("^(?:(?:№|номер|вопрос|задание|задача|упражнение)\\s*)?$number(?=[\\s.:)\\-]|$)", RegexOption.IGNORE_CASE)
        return if (alreadyNumbered.containsMatchIn(title)) title else "№ ${card.questionNumber}. $title"
    }

    private fun uniqueImportant(answer: String, important: String): String {
        fun normalized(text: String) = text.lowercase().replace(Regex("\\s+|\\u200B"), "").trimEnd('.', ';', ':')
        val normalizedAnswer = normalized(answer)
        // Exact textual repetitions add pages without adding information. Different conditions
        // or a genuinely separate explanation are preserved rather than guessed away.
        val lines = important.lines().filter { it.isNotBlank() }
        return if (lines.isNotEmpty() && lines.all { normalized(it).let { text -> text.isNotEmpty() && normalizedAnswer.contains(text) } }) "" else important
    }

    private fun draw(page: PagePlan, index: Int, total: Int, provenanceFooter: String?): Bitmap {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(BACKGROUND)
            val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = BLUE
                style = Paint.Style.STROKE
                strokeWidth = 8f
            }
            canvas.drawCircle(CENTER, CENTER, 514f, pen)
            drawLayout(canvas, engine.layout("$index / $total", counterPaint, 300, Layout.Alignment.ALIGN_CENTER), 390f, 94f)
            pen.style = Paint.Style.FILL
            canvas.drawRoundRect(RectF(440f, 153f, 640f, 159f), 3f, 3f, pen)
            drawLayout(canvas, page.heading, (SIZE - TITLE_WIDTH) / 2f, TITLE_TOP)
            val separatorTop = TITLE_TOP + page.heading.height + 18f
            canvas.drawRoundRect(RectF(220f, separatorTop, 860f, separatorTop + 5f), 2.5f, 2.5f, pen)
            var top = page.bodyTop
            page.answer?.let { layout ->
                drawLayout(canvas, layout, BODY_LEFT, top)
                top += layout.height + if (page.important != null) BLOCK_GAP else 0
            }
            page.important?.let { layout ->
                val box = RectF(BODY_LEFT, top, BODY_LEFT + BODY_WIDTH, top + layout.height + BOX_PADDING * 2)
                assertSafe(box)
                pen.color = Color.rgb(11, 31, 54)
                canvas.drawRoundRect(box, 22f, 22f, pen)
                pen.color = BLUE
                pen.strokeWidth = 2f
                pen.style = Paint.Style.STROKE
                canvas.drawRoundRect(box, 22f, 22f, pen)
                drawLayout(canvas, layout, BODY_LEFT + BOX_PADDING, top + BOX_PADDING)
            }
            val footer = buildList {
                if (page.importantParts > 1) add("Вывод ${page.importantPart} / ${page.importantParts}")
                else if (page.questionPages > 1) add("Часть ${page.questionPage} / ${page.questionPages}")
                if (page.card.confidence != "high") add(confidenceName(page.card.confidence))
            }.joinToString(" · ")
            if (footer.isNotEmpty()) drawLayout(canvas,
                engine.title(footer, notePaint, 580, 42), 250f, 866f)
            provenanceFooter?.takeIf { it.isNotBlank() }?.let {
                // This separate, measured line occupies only the narrow bottom of the circle;
                // answer geometry and its readable 44px font remain exactly the same.
                drawLayout(canvas, engine.title(it, provenancePaint, 500, 42), 290f, 912f)
            }
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }

    private fun confidenceName(confidence: String): String = when (confidence) {
        "medium" -> "проверьте ответ"
        "low" -> "низкая уверенность"
        else -> "проверьте ответ"
    }

    private fun drawLayout(canvas: Canvas, layout: StaticLayout, left: Float, top: Float) {
        assertSafe(RectF(left, top, left + layout.width, top + layout.height))
        canvas.save()
        canvas.translate(left, top)
        layout.draw(canvas)
        canvas.restore()
    }

    /** Checks the rectangle's furthest corner, so even the first/last line stays in the circle. */
    private fun assertSafe(rect: RectF) {
        val x = maxOf(kotlin.math.abs(rect.left - CENTER), kotlin.math.abs(rect.right - CENTER))
        val y = maxOf(kotlin.math.abs(rect.top - CENTER), kotlin.math.abs(rect.bottom - CENTER))
        check(hypot(x, y) <= SAFE_RADIUS) { "Элемент выходит за безопасную круглую область: $rect" }
    }

    companion object {
        const val SIZE = 1080
        const val SAFE_RADIUS = 486f
        private const val CENTER = 540f
        private const val TITLE_WIDTH = 680
        private const val TITLE_HEIGHT = 120
        private const val TITLE_TOP = 200f
        private const val HEADING_GAP = 40f
        private const val BODY_LEFT = 170f
        private const val BODY_WIDTH = 740
        private const val BODY_BOTTOM = 840f
        private const val BOX_PADDING = 18
        private const val IMPORTANT_WIDTH = BODY_WIDTH - BOX_PADDING * 2
        private const val BLOCK_GAP = 18
        private val BACKGROUND = Color.rgb(3, 8, 20)
        private val BLUE = Color.rgb(71, 125, 206)
        private val LIGHT_BLUE = Color.rgb(188, 216, 255)
    }
}
