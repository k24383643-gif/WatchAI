package com.watchai.app.gemini

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

@Serializable
internal data class SourceItem(val id: String, val label: String, val source_text: String, val readable: Boolean)

@Serializable
internal data class SourceTask(
    val question_number: String,
    val title: String,
    val instruction: String,
    val items: List<SourceItem>,
)

@Serializable
internal data class SourceTranscript(
    val subject: String,
    val has_tasks: Boolean,
    val tasks: List<SourceTask>,
    val skip_reason: String,
)

@Serializable
internal data class ItemAnswer(val source_id: String, val answer: String, val important: String, val confidence: String)

@Serializable
internal data class SourceSolution(val source_complete: Boolean, val source_issue: String, val answers: List<ItemAnswer>)

/** Separate wire formats keep the original stored AnalysisResult backwards compatible. */
internal object AccurateAnalysis {
    private val json get() = GeminiResponseParser.json
    private val idPattern = Regex("[A-Za-z0-9_-]{1,64}")
    private val confidenceValues = setOf("high", "medium", "low")

    val transcriptSchema = schema("""
        {"type":"object","properties":{
          "subject":{"type":"string"},"has_tasks":{"type":"boolean"},
          "tasks":{"type":"array","items":{"type":"object","properties":{
            "question_number":{"type":"string"},"title":{"type":"string"},"instruction":{"type":"string"},
            "items":{"type":"array","items":{"type":"object","properties":{
              "id":{"type":"string"},"label":{"type":"string"},"source_text":{"type":"string"},"readable":{"type":"boolean"}
            },"required":["id","label","source_text","readable"]}}
          },"required":["question_number","title","instruction","items"]}},
          "skip_reason":{"type":"string"}
        },"required":["subject","has_tasks","tasks","skip_reason"]}
    """)

    val solutionSchema = schema("""
        {"type":"object","properties":{
          "source_complete":{"type":"boolean"},"source_issue":{"type":"string"},
          "answers":{"type":"array","items":{"type":"object","properties":{
            "source_id":{"type":"string"},"answer":{"type":"string"},"important":{"type":"string"},
            "confidence":{"type":"string","enum":["high","medium","low"]}
          },"required":["source_id","answer","important","confidence"]}}
        },"required":["source_complete","source_issue","answers"]}
    """)

    fun parseTranscript(text: String): SourceTranscript = parseSafely {
        val root = objectRoot(text)
        strings(root, "subject", "skip_reason")
        bool(root, "has_tasks")
        array(root, "tasks").forEach { taskValue ->
            val task = taskValue as? JsonObject ?: invalid()
            strings(task, "question_number", "title", "instruction")
            array(task, "items").forEach { itemValue ->
                val item = itemValue as? JsonObject ?: invalid()
                strings(item, "id", "label", "source_text")
                bool(item, "readable")
            }
        }
        val source = json.decodeFromJsonElement(SourceTranscript.serializer(), root)
        if (source.subject.length > 500 || source.skip_reason.length > 4000 || source.tasks.size > 128) invalid()
        if (source.has_tasks != source.tasks.isNotEmpty()) invalid()
        if (!source.has_tasks && source.skip_reason.isBlank()) invalid()
        if (source.has_tasks && source.subject.isBlank()) invalid()
        val items = source.tasks.flatMap { it.items }
        if (items.size > 256 || items.map { it.id }.toSet().size != items.size) invalid()
        source.tasks.forEach { task ->
            if (task.question_number.length > 100 || task.title.isBlank() || task.title.length > 4000 ||
                task.instruction.length > 12000 || task.items.isEmpty()) invalid()
            task.items.forEach { item ->
                if (!idPattern.matches(item.id) || item.label.length > 100 || item.source_text.isBlank() ||
                    item.source_text.length > 12000) invalid()
            }
        }
        source
    }

    fun parseSolution(text: String): SourceSolution = parseSafely {
        val root = objectRoot(text)
        strings(root, "source_issue")
        bool(root, "source_complete")
        array(root, "answers").forEach { itemValue ->
            val item = itemValue as? JsonObject ?: invalid()
            strings(item, "source_id", "answer", "important", "confidence")
        }
        val solution = json.decodeFromJsonElement(SourceSolution.serializer(), root)
        if (solution.source_issue.length > 4000 || solution.answers.size > 256) invalid()
        if (!solution.source_complete && solution.source_issue.isBlank()) invalid()
        solution.answers.forEach {
            if (!idPattern.matches(it.source_id) || it.answer.isBlank() || it.answer.length > 100000 ||
                it.important.length > 20000 || it.confidence !in confidenceValues) invalid()
        }
        solution
    }

    /** Output is assembled from verified item references, never from a free-form aggregate. */
    fun assemble(source: SourceTranscript, solution: SourceSolution): AnalysisResult {
        if (!solution.source_complete || solution.source_issue.isNotBlank()) {
            throw GeminiException("При сверке фотографии обнаружена неполная или неточная запись условий. Карточки не созданы; повторите обработку более чёткого снимка.", false)
        }
        val expected = source.tasks.flatMap { it.items }.map { it.id }
        if (expected != solution.answers.map { it.source_id }) {
            throw GeminiException("Gemini пропустил, повторил или переставил пункты задания. Неполный ответ не сохранён; повторите обработку.", false)
        }
        if (!source.has_tasks) return AnalysisResult(source.subject, false, emptyList(), source.skip_reason)
        val byId = solution.answers.associateBy { it.source_id }
        val result = AnalysisResult(source.subject, true, source.tasks.map { task ->
            val answers = task.items.map { byId.getValue(it.id) }
            val body = task.items.mapIndexed { index, item ->
                val answer = byId.getValue(item.id).answer.trim()
                val label = item.label.trim().ifBlank { if (task.items.size > 1) "${index + 1}." else "" }
                if (label.isEmpty()) answer else "$label $answer"
            }.joinToString("\n")
            val confidence = when {
                task.items.any { !it.readable } || answers.any { it.confidence == "low" } -> "low"
                answers.any { it.confidence == "medium" } -> "medium"
                else -> "high"
            }
            TaskCard(task.question_number, task.title, body,
                answers.map { it.important.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n"), confidence)
        }, "")
        // Apply the same final size/field rules as one-pass responses and persisted results.
        return GeminiResponseParser.parse(json.encodeToString(AnalysisResult.serializer(), result))
    }

    private fun schema(text: String) = json.parseToJsonElement(text.trimIndent()) as JsonObject
    private fun objectRoot(text: String): JsonObject {
        if (text.length > 1000000) invalid()
        return json.parseToJsonElement(text) as? JsonObject ?: invalid()
    }
    private fun strings(root: JsonObject, vararg keys: String) {
        keys.forEach { if ((root[it] as? JsonPrimitive)?.isString != true) invalid() }
    }
    private fun bool(root: JsonObject, key: String) {
        val value = root[key] as? JsonPrimitive ?: invalid()
        if (value.isString || value.booleanOrNull == null) invalid()
    }
    private fun array(root: JsonObject, key: String) = root[key] as? JsonArray ?: invalid()
    private fun invalid(): Nothing = throw GeminiException("Gemini вернул некорректную структуру чтения или решения задания. Повторите обработку фотографии.", false)
    private inline fun <T> parseSafely(block: () -> T): T = try {
        block()
    } catch (_: SerializationException) { invalid() } catch (_: IllegalArgumentException) { invalid() }
}
