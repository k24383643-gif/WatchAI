package com.watchai.app.renderer

import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.os.LocaleList
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.util.Locale

/** All pagination decisions use the same measured layout that is eventually painted. */
class TextLayoutEngine {
    data class Fragment(val text: String, val remaining: String, val layout: StaticLayout,
        val joinsNextWith: String = " ")

    fun paint(size: Float, color: Int, bold: Boolean = false): TextPaint =
        TextPaint(TextPaint.ANTI_ALIAS_FLAG or TextPaint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = size
            this.color = color
            typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
            textLocales = LocaleList(Locale.forLanguageTag("ru-RU"))
        }

    fun layout(text: String, paint: TextPaint, width: Int,
        alignment: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(alignment)
            .setIncludePad(true)
            .setLineSpacing(4f, 1f)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
            // A page must never end in an unmarked, automatically hyphenated Russian word.
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()

    fun prepare(text: String): String = buildString {
        val source = text.replace("\r\n", "\n").replace('\r', '\n')
            .replace(Regex("[ \\t]+\\n"), "\n").replace(Regex("\\n{3,}"), "\n\n").trim()
        source.forEachIndexed { index, character ->
            append(character)
            // A break after a complete operator preserves the expression and every sign.
            // It also prevents long expressions becoming one unbreakable horizontal line.
            if (character in "+−=≠≤≥⇒→;" && index < source.lastIndex &&
                !source[index + 1].isWhitespace() && source[index + 1] != '\u200B') {
                append('\u200B')
            }
        }
    }

    fun takePage(text: String, paint: TextPaint, width: Int, maxHeight: Int): Fragment {
        require(text.isNotEmpty()) { "Невозможно разместить пустой текст" }
        val complete = layout(text, paint, width)
        if (complete.height <= maxHeight) return Fragment(text, "", complete)
        var lineCount = 0
        while (lineCount < complete.lineCount && complete.getLineBottom(lineCount) <= maxHeight) {
            lineCount++
        }
        if (lineCount == 0) throw CardLayoutException("Даже одна строка не помещается в безопасную область карточки")
        var end = safeBoundary(text, complete.getLineEnd(lineCount - 1))
        // Numbered answers, calculation steps and paragraphs remain whole when they fit on a page.
        // A large paragraph can still be split, preferably at a complete sentence.
        val paragraphEnd = text.lastIndexOf('\n', (end - 1).coerceAtLeast(0))
        if (paragraphEnd > 0) {
            val nextStart = paragraphEnd + 1
            val nextEnd = text.indexOf('\n', nextStart).takeIf { it >= 0 } ?: text.length
            if (layout(text.substring(nextStart, nextEnd), paint, width).height <= maxHeight) {
                end = paragraphEnd
            }
        }
        val endsParagraph = (end < text.length && text[end] == '\n') || text[end - 1] == '\n'
        if (!endsParagraph) {
            val sentenceEnd = sentenceBoundary(text, end)
            if (sentenceEnd > 0 && layout(text.substring(0, sentenceEnd), paint, width).height >= maxHeight * .55f) {
                end = sentenceEnd
            } else {
                // A genuinely oversized definition can be divided after a clause. Do not
                // sacrifice most of a page to a distant comma.
                val clauseEnd = (end - 1 downTo 1).firstOrNull { text[it] in ",:;" }?.plus(1)
                if (clauseEnd != null && layout(text.substring(0, clauseEnd), paint, width).height >= maxHeight * .72f) end = clauseEnd
            }
        }
        // A freshly measured fragment can have a slightly taller final line. Verify, never clip.
        while (end > 0) {
            val fragment = text.substring(0, end).trimEnd()
            val continuation = end < text.length && !isBoundary(text, end)
            val measured = layout(fragment + if (continuation) "↪" else "", paint, width)
            if (fragment.isNotEmpty() && measured.height <= maxHeight) {
                val gap = text.substring(fragment.length, end) + text.substring(end).takeWhile(Char::isWhitespace)
                return Fragment(fragment, text.substring(end).trimStart(), measured,
                    if ('\n' in gap) "\n" else if (continuation) "" else " ")
            }
            lineCount--
            if (lineCount == 0) break
            end = safeBoundary(text, complete.getLineEnd(lineCount - 1))
        }
        throw CardLayoutException("Текст не удалось безопасно разделить на страницы")
    }

    /** Balances the final two pages instead of leaving a one-line tail after a packed page. */
    fun paginate(text: String, paint: TextPaint, width: Int, maxHeight: Int, maxPages: Int = 100): List<Fragment> {
        val pages = mutableListOf<Fragment>()
        var remaining = text
        while (remaining.isNotEmpty()) {
            if (pages.size >= maxPages) throw CardLayoutException("Ответ требует больше $maxPages карточек. Увеличьте лимит в настройках и повторите обработку. Текст не был обрезан.")
            val fragment = takePage(remaining, paint, width, maxHeight)
            pages += fragment
            remaining = fragment.remaining
        }
        if (pages.size >= 2 && pages.last().layout.height < maxHeight * .35f) {
            val previous = pages[pages.lastIndex - 1]
            val last = pages.last()
            val combined = previous.text + previous.joinsNextWith + last.text
            val target = ((previous.layout.height + last.layout.height) / 2f).toInt()
            val candidates = Regex("\\s+|\\u200B").findAll(combined)
                .map { safeBoundary(combined, it.range.last + 1) }.distinct().filter { it in 1 until combined.length }
            var best: Pair<Fragment, Fragment>? = null
            var bestDifference = Int.MAX_VALUE
            for (boundary in candidates) {
                // Preserve an item/paragraph that fits as a whole, even during balancing.
                val start = combined.lastIndexOf('\n', boundary - 2).let { if (it < 0) 0 else it + 1 }
                val end = combined.indexOf('\n', boundary).let { if (it < 0) combined.length else it }
                if (combined[boundary - 1] != '\n' && layout(combined.substring(start, end), paint, width).height <= maxHeight) continue
                val leftText = combined.substring(0, boundary).trim()
                val rightText = combined.substring(boundary).trim()
                if (leftText.isEmpty() || rightText.isEmpty()) continue
                val left = layout(leftText, paint, width)
                val right = layout(rightText, paint, width)
                if (left.height > maxHeight || right.height > maxHeight) continue
                val semanticBreak = combined[boundary - 1] == '\n' || leftText.last() in ",:;.!?"
                val difference = kotlin.math.abs(left.height - target) + kotlin.math.abs(left.height - right.height) +
                    if (semanticBreak) 0 else (paint.fontSpacing * 4).toInt()
                if (difference < bestDifference) {
                    bestDifference = difference
                    best = Fragment(leftText, rightText, left,
                        if (combined[boundary - 1] == '\n') "\n" else " ") to Fragment(rightText, "", right)
                }
            }
            best?.let { (left, right) ->
                if (minOf(left.layout.height, right.layout.height) > last.layout.height) {
                    pages[pages.lastIndex - 1] = left
                    pages[pages.lastIndex] = right
                }
            }
        }
        return pages
    }

    private fun isBoundary(text: String, end: Int): Boolean = end == text.length ||
        text[end].isWhitespace() || text[end - 1].isWhitespace() || text[end - 1] == '\u200B' || text[end] in "+−=≠≤≥⇒→"

    private fun safeBoundary(text: String, proposed: Int): Int {
        val previous = if (isBoundary(text, proposed)) proposed else
            (proposed - 1 downTo 1).firstOrNull { text[it].isWhitespace() || text[it] == '\u200B' }?.plus(1) ?: proposed
        var last = previous - 1
        while (last > 0 && (text[last].isWhitespace() || text[last] == '\u200B')) last--
        // An operator belongs to the expression that follows it, never to a page on its own.
        if (last > 0 && text[last] in "+−=≠≤≥⇒→" && previous < text.length) return last
        // Only a token longer than the whole page may require a visible continuation marker.
        return previous
    }

    private fun sentenceBoundary(text: String, end: Int): Int {
        for (index in end - 1 downTo 1) {
            if (text[index] in ".!?;" && index + 1 < text.length && text[index + 1].isWhitespace() &&
                !(text[index] == '.' && text[index - 1].isDigit())) return index + 1
        }
        return 0
    }

    /** Long titles are visibly abbreviated, never drawn with an invisible clipped tail. */
    fun title(text: String, paint: TextPaint, width: Int, maxHeight: Int): StaticLayout {
        val normalized = text.replace('\n', ' ').trim().ifEmpty { "Учебное задание" }
        val complete = layout(normalized, paint, width, Layout.Alignment.ALIGN_CENTER)
        if (complete.height <= maxHeight) return complete
        var low = 1
        var high = normalized.length
        var best = "…"
        var bestEnd = 0
        while (low <= high) {
            val middle = (low + high) / 2
            // Avoid separating the two UTF-16 units of a mathematical symbol/emoji.
            val safeEnd = if (middle < normalized.length && Character.isLowSurrogate(normalized[middle])) middle - 1 else middle
            val candidate = normalized.take(safeEnd).trimEnd() + "…"
            if (layout(candidate, paint, width, Layout.Alignment.ALIGN_CENTER).height <= maxHeight) {
                best = candidate
                bestEnd = safeEnd
                low = middle + 1
            } else high = middle - 1
        }
        // Finish a shortened Russian title at a word boundary when one is available.
        // A single unbroken identifier can still require a visible ellipsis.
        if (bestEnd in 1 until normalized.length && !normalized[bestEnd].isWhitespace() &&
            !normalized[bestEnd - 1].isWhitespace()) {
            val boundary = normalized.take(bestEnd).indexOfLast(Char::isWhitespace)
            if (boundary > 0) best = normalized.take(boundary).trimEnd() + "…"
        }
        return layout(best, paint, width, Layout.Alignment.ALIGN_CENTER)
    }
}

class CardLayoutException(message: String) : IllegalArgumentException(message)
