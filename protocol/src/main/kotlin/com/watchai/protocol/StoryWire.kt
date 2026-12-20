package com.watchai.protocol

import java.nio.charset.CharacterCodingException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

@Serializable
data class StoryVocabulary(val id: String, val words: String, val updatedAt: Long)

@Serializable
data class StoryRequest(
    val id: String,
    val vocabularyId: String,
    val targetPhoneNodeId: String,
    val topic: String,
    val createdAt: Long,
)

@Serializable
data class StoryReply(val requestId: String, val text: String? = null, val error: String? = null)

/** The story flow has its own paths and limits; it does not modify the card protocol. */
object StoryWire {
    const val ROOT = "/watchai/story/v1"
    const val VOCABULARY_PATH = "$ROOT/vocabulary"
    const val REQUEST_PATH = "$ROOT/request"
    const val RESULT_PREFIX = "$ROOT/result/"
    const val PAYLOAD_KEY = "story_payload"
    const val MAX_WORDS_CHARS = 1500
    const val MAX_TOPIC_CHARS = 500
    const val MAX_STORY_CHARS = 2200
    const val MAX_ERROR_CHARS = 500
    const val MAX_PAYLOAD_BYTES = 10 * 1024
    const val REQUEST_TTL_MS = 15 * 60_000L
    private const val CLOCK_SKEW_MS = 60_000L

    private val json = Json { isLenient = false }
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val node = Regex("[A-Za-z0-9._-]{1,128}")
    private val vocabularyKeys = setOf("id", "words", "updatedAt")
    private val requestKeys = setOf("id", "vocabularyId", "targetPhoneNodeId", "topic", "createdAt")
    private val replyKeys = setOf("requestId", "text", "error")

    fun resultPath(watchNodeId: String): String = RESULT_PREFIX + watchNodeId.also(::requireNode)

    fun isFresh(createdAt: Long, now: Long): Boolean =
        createdAt > 0 && now > 0 && now - createdAt in -CLOCK_SKEW_MS..REQUEST_TTL_MS

    fun encodeVocabulary(vocabulary: StoryVocabulary): ByteArray {
        validate(vocabulary)
        return encode(json.encodeToString(vocabulary))
    }

    fun decodeVocabulary(bytes: ByteArray): StoryVocabulary {
        val value = decodeObject(bytes)
        require(value.keys == vocabularyKeys) { "Invalid story vocabulary fields" }
        return StoryVocabulary(value.string("id"), value.string("words"), value.timestamp("updatedAt")).also(::validate)
    }

    fun encodeRequest(request: StoryRequest): ByteArray {
        validate(request)
        return encode(json.encodeToString(request))
    }

    fun decodeRequest(bytes: ByteArray): StoryRequest {
        val value = decodeObject(bytes)
        require(value.keys == requestKeys) { "Invalid story request fields" }
        return StoryRequest(
            id = value.string("id"),
            vocabularyId = value.string("vocabularyId"),
            targetPhoneNodeId = value.string("targetPhoneNodeId"),
            topic = value.string("topic"),
            createdAt = value.timestamp("createdAt"),
        ).also(::validate)
    }

    fun encodeReply(reply: StoryReply): ByteArray {
        validate(reply)
        return encode(json.encodeToString(reply))
    }

    fun decodeReply(bytes: ByteArray): StoryReply {
        val value = decodeObject(bytes)
        require(value.keys.all { it in replyKeys }) { "Invalid story reply fields" }
        return StoryReply(value.string("requestId"), value.optionalString("text"), value.optionalString("error")).also(::validate)
    }

    private fun validate(vocabulary: StoryVocabulary) {
        require(uuid.matches(vocabulary.id) && vocabulary.updatedAt > 0) { "Invalid story vocabulary identity" }
        requireText(vocabulary.words, MAX_WORDS_CHARS)
    }

    private fun validate(request: StoryRequest) {
        require(uuid.matches(request.id) && uuid.matches(request.vocabularyId) && request.createdAt > 0) {
            "Invalid story request identity"
        }
        requireNode(request.targetPhoneNodeId)
        requireText(request.topic, MAX_TOPIC_CHARS)
    }

    private fun validate(reply: StoryReply) {
        require(uuid.matches(reply.requestId) && ((reply.text != null) xor (reply.error != null))) {
            "Invalid story reply"
        }
        reply.text?.let { requireText(it, MAX_STORY_CHARS) }
        reply.error?.let { requireText(it, MAX_ERROR_CHARS) }
    }

    private fun requireNode(value: String) {
        require(node.matches(value) && value != "." && value != "..") { "Invalid story node ID" }
    }

    private fun requireText(value: String, maxChars: Int) {
        require(value.length <= maxChars && value.isNotBlank()) { "Invalid story text length" }
        // A JSON escape can introduce a lone UTF-16 surrogate even if the bytes are valid UTF-8.
        value.forEachIndexed { index, char ->
            require(when {
                char.isHighSurrogate() -> value.getOrNull(index + 1)?.isLowSurrogate() == true
                char.isLowSurrogate() -> value.getOrNull(index - 1)?.isHighSurrogate() == true
                else -> !char.isISOControl() || char in "\r\n\t"
            }) { "Invalid character in story text" }
        }
    }

    private fun JsonObject.string(key: String): String = requireNotNull(optionalString(key)) { "Missing story text field" }

    private fun JsonObject.optionalString(key: String): String? {
        val value = this[key] ?: return null
        if (value == JsonNull) return null
        require(value is JsonPrimitive && value.isString) { "Invalid story text field" }
        return value.content
    }

    private fun JsonObject.timestamp(key: String): Long {
        val value = this[key]
        require(value is JsonPrimitive && !value.isString) { "Invalid story timestamp field" }
        return requireNotNull(value.longOrNull) { "Invalid story timestamp field" }
    }

    private fun encode(value: String): ByteArray = value.encodeToByteArray(throwOnInvalidSequence = true).also(::checkSize)

    private fun decodeObject(bytes: ByteArray): JsonObject {
        checkSize(bytes)
        val value = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw IllegalArgumentException("Invalid story payload encoding", error)
        }
        return requireNotNull(json.parseToJsonElement(value) as? JsonObject) { "Invalid story payload" }
    }

    private fun checkSize(bytes: ByteArray) {
        require(bytes.size in 1..MAX_PAYLOAD_BYTES) { "Invalid story payload size" }
    }
}
