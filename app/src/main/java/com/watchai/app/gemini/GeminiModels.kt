package com.watchai.app.gemini

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

@Serializable
data class TaskCard(
    @SerialName("question_number") val questionNumber: String,
    val title: String,
    val answer: String,
    val important: String,
    val confidence: String,
)

@Serializable
data class AnalysisResult(
    val subject: String,
    @SerialName("has_tasks") val hasTasks: Boolean,
    val cards: List<TaskCard>,
    @SerialName("skip_reason") val skipReason: String = "",
)

class GeminiException(
    message: String,
    val retryable: Boolean,
    val retryAfterSeconds: Long? = null,
) : Exception(message)

/**
 * The API schema specifies structure, required fields and enums. Extra-field rejection and size
 * limits are enforced locally: not every supported Gemini deployment accepts those schema keywords.
 */
object GeminiResponseParser {
    val json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        coerceInputValues = false
        encodeDefaults = true
    }

    val schema: JsonObject = json.parseToJsonElement(
        """
        {
          "type":"object",
          "properties":{
            "subject":{"type":"string"},
            "has_tasks":{"type":"boolean"},
            "cards":{
              "type":"array",
              "items":{
                "type":"object",
                "properties":{
                  "question_number":{"type":"string"},
                  "title":{"type":"string"},
                  "answer":{"type":"string"},
                  "important":{"type":"string"},
                  "confidence":{"type":"string","enum":["high","medium","low"]}
                },
                "required":["question_number","title","answer","important","confidence"]
              }
            },
            "skip_reason":{"type":"string"}
          },
          "required":["subject","has_tasks","cards","skip_reason"]
        }
        """.trimIndent(),
    ) as JsonObject

    fun parse(text: String): AnalysisResult {
        if (text.length > 1_000_000) invalid("Ответ Gemini слишком большой.")
        val result = try {
            // skip_reason is required on the wire, although the Kotlin model has a useful default.
            val root = json.parseToJsonElement(text) as? JsonObject
                ?: invalid("Gemini вернул JSON неподходящего типа.")
            requireString(root, "subject")
            requireString(root, "skip_reason")
            val flag = root["has_tasks"] as? JsonPrimitive
            if (flag == null || flag.isString || flag.booleanOrNull == null) invalid("Некорректный признак наличия заданий.")
            val cards = root["cards"] as? JsonArray ?: invalid("В ответе Gemini отсутствует список заданий.")
            cards.forEach { element ->
                val card = element as? JsonObject ?: invalid("Некорректное задание в ответе Gemini.")
                listOf("question_number", "title", "answer", "important", "confidence").forEach { requireString(card, it) }
            }
            json.decodeFromJsonElement(AnalysisResult.serializer(), root)
        } catch (error: SerializationException) {
            invalid("Gemini вернул некорректный JSON. Повторите обработку фотографии.")
        } catch (error: IllegalArgumentException) {
            invalid("Gemini вернул некорректный JSON. Повторите обработку фотографии.")
        }
        if (result.subject.length > 500 || result.skipReason.length > 4_000) invalid("Некорректные поля ответа Gemini.")
        if (result.cards.size > 128) invalid("Gemini вернул слишком много заданий.")
        if (result.hasTasks && result.cards.isEmpty()) invalid("Gemini сообщил о заданиях, но не вернул ответы.")
        if (!result.hasTasks && result.cards.isNotEmpty()) invalid("В ответе Gemini противоречивый список заданий.")
        if (!result.hasTasks && result.skipReason.isBlank()) invalid("Gemini не указал причину пропуска фотографии.")
        if (result.hasTasks && result.subject.isBlank()) invalid("Gemini не определил предмет.")
        result.cards.forEach { card ->
            if (card.title.isBlank() || card.answer.isBlank()) invalid("Gemini вернул пустой вопрос или ответ.")
            if (card.confidence !in setOf("high", "medium", "low")) invalid("Некорректная оценка уверенности Gemini.")
            if (card.questionNumber.length > 100 || card.title.length > 4_000 ||
                card.answer.length > 100_000 || card.important.length > 20_000
            ) invalid("Один из ответов Gemini превышает допустимый размер.")
        }
        return result
    }

    private fun requireString(objectValue: JsonObject, key: String) {
        val value = objectValue[key] as? JsonPrimitive
        if (value?.isString != true) invalid("В ответе Gemini отсутствует обязательное текстовое поле $key.")
    }

    private fun invalid(message: String): Nothing = throw GeminiException(message, retryable = false)
}
