package com.watchai.app.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AccurateAnalysisTest {
    private fun source() = AccurateAnalysis.parseTranscript(TRANSCRIPT)
    private fun solution() = AccurateAnalysis.parseSolution(SOLUTION)

    @Test fun everySourceItemIsAssembledInOrderIntoItsOriginalQuestion() {
        val result = AccurateAnalysis.assemble(source(), solution())
        assertTrue(result.hasTasks)
        assertEquals(listOf("8", "9"), result.cards.map { it.questionNumber })
        assertEquals("а) 4\nб) 9", result.cards.first().answer)
        assertEquals("5 м", result.cards.last().answer)
        assertEquals("medium", result.cards.last().confidence)
        val stored = GeminiResponseParser.json.encodeToString(AnalysisResult.serializer(), result)
        assertEquals(result, GeminiResponseParser.parse(stored))
        assertFalse(stored.contains("source_id"))
    }

    @Test fun missingDuplicateUnknownAndReorderedReferencesCannotPublishPartialResults() {
        val original = solution()
        listOf(
            original.answers.drop(1),
            listOf(original.answers[0], original.answers[0], original.answers[2]),
            original.answers.mapIndexed { index, answer -> if (index == 1) answer.copy(source_id = "unknown") else answer },
            original.answers.reversed(),
            original.answers + original.answers.last(),
        ).forEach { answers ->
            val error = rejected { AccurateAnalysis.assemble(source(), original.copy(answers = answers)) }
            assertTrue(error.message.orEmpty().contains("пропустил"))
        }
    }

    @Test fun incompleteTranscriptDetectedBySecondPassCannotPublishAnyAnswer() {
        val error = rejected {
            AccurateAnalysis.assemble(source(), solution().copy(source_complete = false, source_issue = "Пропущена строка"))
        }
        assertTrue(error.message.orEmpty().contains("неполная"))
    }

    @Test fun sourceIssueBlocksPublicationEvenIfTheModelAlsoClaimsCompleteness() {
        val error = rejected {
            AccurateAnalysis.assemble(source(), solution().copy(source_complete = true, source_issue = "Неверно прочитан знак"))
        }
        assertTrue(error.message.orEmpty().contains("неполная"))
    }

    @Test fun unreadableSourceCannotBecomeAHighConfidenceCard() {
        val original = source()
        val first = original.tasks.first()
        val uncertain = original.copy(tasks = listOf(first.copy(items = first.items.map { it.copy(readable = false) })) + original.tasks.drop(1))
        assertEquals("low", AccurateAnalysis.assemble(uncertain, solution()).cards.first().confidence)
    }

    @Test fun unlabelledListsAreNumberedLocallySoAnAggregateCannotLoseAnItem() {
        val original = source()
        val first = original.tasks.first()
        val unlabelled = original.copy(tasks = listOf(first.copy(items = first.items.map { it.copy(label = "") })) + original.tasks.drop(1))
        assertEquals("1. 4\n2. 9", AccurateAnalysis.assemble(unlabelled, solution()).cards.first().answer)
    }

    @Test fun duplicateSourceIdsAndOldOrMistypedWireFormatsAreRejected() {
        listOf(
            TRANSCRIPT.replace("\"b\"", "\"a\""),
            TRANSCRIPT.replace("\"readable\":true", "\"readable\":\"true\""),
            TRANSCRIPT.replace("\"label\":\"а)\"", "\"label\":1"),
            """{"subject":"Математика","has_tasks":true,"cards":[],"skip_reason":""}""",
            TRANSCRIPT.replace("\"source_text\":\"2 + 2\"", "\"source_text\":\"\""),
        ).forEach { text -> rejected { AccurateAnalysis.parseTranscript(text) } }
        listOf(
            SOLUTION.replace("\"confidence\":\"high\"", "\"confidence\":\"certain\""),
            SOLUTION.replace("\"source_complete\":true", "\"source_complete\":\"true\""),
            SOLUTION.replace("\"source_id\":\"a\"", "\"source_id\":1"),
            """{"subject":"Математика","has_tasks":true,"cards":[],"skip_reason":""}""",
        ).forEach { text -> rejected { AccurateAnalysis.parseSolution(text) } }
    }

    @Test fun noTasksStillRequiresSuccessfulImageVerificationAndNoInventedAnswer() {
        val source = AccurateAnalysis.parseTranscript("""{"subject":"","has_tasks":false,"tasks":[],"skip_reason":"Заданий нет"}""")
        val empty = AccurateAnalysis.parseSolution("""{"source_complete":true,"source_issue":"","answers":[]}""")
        assertFalse(AccurateAnalysis.assemble(source, empty).hasTasks)
        rejected { AccurateAnalysis.assemble(source, solution()) }
        rejected { AccurateAnalysis.parseTranscript("""{"subject":"","has_tasks":false,"tasks":[],"skip_reason":""}""") }
    }

    private fun rejected(block: () -> Unit): GeminiException {
        try {
            block()
            fail("Expected a structured-source or coverage rejection")
        } catch (error: GeminiException) {
            assertFalse(error.retryable)
            return error
        }
        error("unreachable")
    }

    companion object {
        private const val TRANSCRIPT = """{"subject":"Математика","has_tasks":true,"tasks":[{"question_number":"8","title":"Вычисления","instruction":"Вычислите","items":[{"id":"a","label":"а)","source_text":"2 + 2","readable":true},{"id":"b","label":"б)","source_text":"3 × 3","readable":true}]},{"question_number":"9","title":"Длина","instruction":"Найдите длину","items":[{"id":"c","label":"","source_text":"Длина по рисунку","readable":true}]}],"skip_reason":""}"""
        private const val SOLUTION = """{"source_complete":true,"source_issue":"","answers":[{"source_id":"a","answer":"4","important":"","confidence":"high"},{"source_id":"b","answer":"9","important":"","confidence":"high"},{"source_id":"c","answer":"5 м","important":"","confidence":"medium"}]}"""
    }
}
