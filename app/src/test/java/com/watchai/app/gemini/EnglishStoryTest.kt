package com.watchai.app.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EnglishStoryTest {
    @Test fun parsesAllDelimitersAndKeepsTheFirstSpellingOfEachDistinctEntry() {
        val request = EnglishStoryRequest.parse(" River, ice  cream;RIVER\r\nwell-known\ndon't;don’t", "  Поездка  ")
        assertEquals(listOf("River", "ice cream", "well-known", "don't"), request.words)
        assertEquals("Поездка", request.topic)
    }

    @Test fun requiresATopicAndBoundsBothFieldsAndTheNumberOfDistinctTerms() {
        reject("cat", "   ", "тем")
        reject("cat", "x".repeat(EnglishStoryRequest.MAX_TOPIC_CHARS + 1), "тем")
        reject("x".repeat(EnglishStoryRequest.MAX_WORDS_TEXT_CHARS + 1), "Animals", "список")
        reject(", ;\n", "Animals", "хотя бы одно")
        val letters = ('a'..'u').joinToString(",")
        reject(letters, "Animals", "20")
        assertEquals(20, EnglishStoryRequest.parse(('a'..'t').joinToString(","), "Letters").words.size)
    }

    @Test fun acceptsLatinAccentsAndInternalApostrophesAndHyphensButRejectsOtherInput() {
        val request = EnglishStoryRequest.parse("café, don't, well‑known", "A café in town")
        assertEquals(3, request.words.size)
        listOf("русский", "good!", "Ice 9", "cat/dog", "-word", "word--word", "one two three four five six seven").forEach {
            reject(it, "Travel", "английские")
        }
    }

    @Test fun requiresStandaloneExactTermsAndDoesNotCountInflectionsOrSubstrings() {
        val request = EnglishStoryRequest.parse("cat, ice cream, run, sky", "Adventure")
        assertEquals(listOf("cat", "ice cream", "run", "sky"),
            request.missingWords("Catalogs, a cat's bowl, black-cat, ice creams, rice cream, running, skyline and sky2."))
        assertEquals(emptyList<String>(), request.missingWords("'CAT', ICE\nCREAM, Run and sky."))
        assertEquals(listOf("cat", "ice cream", "run", "sky"), request.missingWords("Cats and ice-cream runners took a skyline trail."))
    }

    @Test fun punctuationTypographyIsEquivalentButLongerCompoundsStillDoNotMatch() {
        val request = EnglishStoryRequest.parse("don't, well-known, café", "A journey")
        assertEquals(emptyList<String>(), request.missingWords("‘Don’t,’ said the well‑known writer at the cafe\u0301."))
        assertEquals(listOf("don't", "well-known", "café"), request.missingWords("Don't've, super‐well-known and cafés."))
    }

    @Test fun rejectsLanguageFormatAndLengthInsteadOfReturningInvalidOutput() {
        listOf("A tiny draft.", "# A heading\n$STORY", "${STORY} Текст.", STORY.repeat(10)).forEach { input ->
            try {
                EnglishStoryRequest.cleanOutput(input)
                fail("Invalid story accepted")
            } catch (error: GeminiException) {
                assertFalse(error.retryable)
            }
        }
        assertEquals(STORY, EnglishStoryRequest.cleanOutput("\r\n$STORY\r\n"))
    }

    private fun reject(words: String, topic: String, expected: String) {
        try {
            EnglishStoryRequest.parse(words, topic)
            fail("Invalid story request accepted")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains(expected, ignoreCase = true))
        }
    }

    companion object {
        private const val STORY = "At dawn, Mira found a quiet river behind the old library. She bought ice cream for her brother and waited until the morning fog lifted. They walked home together, planning another trip for Sunday."
    }
}
