package com.watchai.app.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GeminiResponseParserTest {
    @Test fun validMultipleQuestionsRemainInOrder() {
        val result = GeminiResponseParser.parse("""{"subject":"Математика","has_tasks":true,"cards":[${card("32")},${card("33")}],"skip_reason":""}""")
        assertTrue(result.hasTasks)
        assertEquals(listOf("32", "33"), result.cards.map { it.questionNumber })
    }

    @Test fun noTasksNeedsAnExplanation() {
        val result = GeminiResponseParser.parse("""{"subject":"","has_tasks":false,"cards":[],"skip_reason":"Нечёткое фото"}""")
        assertFalse(result.hasTasks)
        assertEquals("Нечёткое фото", result.skipReason)
        rejects("""{"subject":"","has_tasks":false,"cards":[],"skip_reason":""}""")
    }

    @Test fun malformedAndMissingRequiredFieldsReturnAnActionableException() {
        listOf("not JSON", "{}", "[]", """{"subject":"Математика","has_tasks":true,"cards":[],"skip_reason":""}""",
            """{"subject":"Математика","has_tasks":true,"cards":[${card("1")}]}""").forEach(::rejects)
    }

    @Test fun schemaTypesAndConfidenceAreStrict() {
        val valid = """{"subject":"Математика","has_tasks":true,"cards":[${card("1")}],"skip_reason":""}"""
        rejects(valid.replace("\"has_tasks\":true", "\"has_tasks\":\"true\""))
        rejects(valid.replace("\"title\":\"Вопрос\"", "\"title\":42"))
        rejects(valid.replace("\"high\"", "\"certain\""))
        rejects(valid.replace("\"answer\":\"Ответ\"", "\"answer\":\"\""))
        rejects(valid.replace("\"important\":\"\"", "\"important\":null"))
        rejects(valid.replace("\"skip_reason\":\"\"", "\"skip_reason\":\"\",\"surprise\":true"))
    }

    @Test fun uncertainAnswersArePreserved() {
        val text = """{"subject":"Математика","has_tasks":true,"cards":[${card("1").replace("high", "low")}],"skip_reason":""}"""
        assertEquals("low", GeminiResponseParser.parse(text).cards.single().confidence)
    }

    @Test fun unknownFieldsAreRejectedAtBothObjectLevels() {
        val valid = """{"subject":"Математика","has_tasks":true,"cards":[${card("1")}],"skip_reason":""}"""
        rejects(valid.replace("\"skip_reason\":\"\"", "\"skip_reason\":\"\",\"extra_root\":true"))
        rejects(valid.replace("\"confidence\":\"high\"", "\"confidence\":\"high\",\"extra_card\":true"))
    }

    @Test fun localCardLimitIsEnforcedWithoutApiSchemaSizeKeywords() {
        fun response(count: Int) = """{"subject":"Математика","has_tasks":true,"cards":[${(1..count).joinToString(",") { card(it.toString()) }}],"skip_reason":""}"""
        assertEquals(128, GeminiResponseParser.parse(response(128)).cards.size)
        rejects(response(129))
    }

    private fun rejects(text: String) {
        try {
            GeminiResponseParser.parse(text)
            fail("Invalid response must fail validation")
        } catch (error: GeminiException) {
            assertFalse(error.retryable)
            assertTrue(error.message.orEmpty().isNotBlank())
        }
    }

    private fun card(number: String) = """{"question_number":"$number","title":"Вопрос","answer":"Ответ","important":"","confidence":"high"}"""
}
