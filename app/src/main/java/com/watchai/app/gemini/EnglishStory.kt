package com.watchai.app.gemini

import java.text.Normalizer
import java.util.Collections
import java.util.Locale

class EnglishStoryRequest private constructor(
    val words: List<String>,
    val topic: String,
) {
    private val requiredTerms = words.map { word ->
        val phrase = matchForm(word).split(' ').joinToString("[\\s\\p{Zs}]+") { Regex.escape(it) }
        // A word inside another word, possessive, contraction or hyphenated compound does not
        // count. Quotation marks and dashes used as punctuation still count as boundaries.
        Regex("(?<!$WORD_CHAR)(?<!$WORD_CHAR$CONNECTOR)$phrase(?!$WORD_CHAR|$CONNECTOR$WORD_CHAR)", RegexOption.IGNORE_CASE)
    }

    internal fun missingWords(story: String): List<String> {
        val normalized = matchForm(story)
        return words.filterIndexed { index, _ -> !requiredTerms[index].containsMatchIn(normalized) }
    }

    companion object {
        const val MAX_WORDS_TEXT_CHARS = 1500
        const val MAX_TOPIC_CHARS = 500
        const val MAX_TERMS = 20
        private const val MAX_TERM_CHARS = 64
        private const val WORD_CHAR = "[\\p{L}\\p{M}\\p{N}_]"
        private const val CONNECTOR = "[-'’‐‑]"
        private const val TOKEN = "\\p{L}+(?:$CONNECTOR\\p{L}+)*"
        private val phrasePattern = Regex("$TOKEN(?: $TOKEN){0,5}")
        private val spaces = Regex("[\\p{Zs}\\t]+")
        private val wordPattern = Regex(TOKEN)
        private val markdownLine = Regex("(?m)^[\\t ]*(?:#{1,6}[\\t ]|[-*+][\\t ]|[0-9]+[.)][\\t ])")

        fun parse(wordsText: String, topic: String): EnglishStoryRequest {
            val terms = parseVocabulary(wordsText)
            require(topic.length <= MAX_TOPIC_CHARS) { "Тема должна быть не длиннее $MAX_TOPIC_CHARS символов." }
            require(topic.none { it.isISOControl() && it !in "\n\r\t" }) { "В теме есть недопустимые символы." }
            val cleanTopic = topic.trim()
            require(cleanTopic.isNotBlank()) { "Введите тему рассказа." }
            return EnglishStoryRequest(terms, cleanTopic)
        }

        fun parseVocabulary(wordsText: String): List<String> {
            require(wordsText.length <= MAX_WORDS_TEXT_CHARS) { "Список слов должен быть не длиннее $MAX_WORDS_TEXT_CHARS символов." }
            val terms = wordsText.split(',', ';', '\n', '\r').map { nfc(it.trim()).replace(spaces, " ") }
                .filter(String::isNotEmpty).distinctBy { matchForm(it).lowercase(Locale.ROOT) }
            require(terms.isNotEmpty()) { "Введите хотя бы одно английское слово или выражение." }
            require(terms.size <= MAX_TERMS) { "Можно указать до $MAX_TERMS разных слов и выражений." }
            require(terms.all { it.length <= MAX_TERM_CHARS && phrasePattern.matches(it) && hasOnlyLatinLetters(it) }) {
                "Используйте английские слова и выражения до 6 слов и $MAX_TERM_CHARS символов. Разделяйте их запятыми, точкой с запятой или новой строкой."
            }
            return Collections.unmodifiableList(terms)
        }

        internal fun cleanOutput(text: String): String {
            val story = nfc(text.replace("\r\n", "\n").replace('\r', '\n').trim())
            if (story.length > 2200 || wordPattern.findAll(story).count() !in 20..180) {
                throw GeminiException("Gemini вернул рассказ неподходящей длины. Попробуйте создать его ещё раз.", false)
            }
            if (!hasOnlyLatinLetters(story) || story.any { it.isISOControl() && it !in "\n\t" } ||
                "```" in story || markdownLine.containsMatchIn(story)) {
                throw GeminiException("Gemini не вернул связный английский рассказ обычным текстом. Попробуйте ещё раз.", false)
            }
            return story
        }

        private fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
        private fun matchForm(text: String): String = nfc(text).replace('’', '\'').replace('‐', '-').replace('‑', '-')
        private fun hasOnlyLatinLetters(text: String): Boolean = text.none {
            it.isLetter() && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.LATIN
        }
    }
}
