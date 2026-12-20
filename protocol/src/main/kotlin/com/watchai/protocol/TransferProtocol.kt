package com.watchai.protocol

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object TransferProtocol {
    const val VERSION = 1
    const val BATCH_PREFIX = "/watchai/v1/batch/"
    const val ACK_PREFIX = "/watchai/v1/ack/"
    const val CAPABILITY = "watch_ai_receiver_v1"
    const val MAX_CARDS = 100
    const val MAX_CARD_BYTES = 4 * 1024 * 1024
    const val MAX_BATCH_BYTES = 24 * 1024 * 1024
    const val MAX_METADATA_BYTES = 64 * 1024
    const val MANIFEST_KEY = "manifest"
    const val ACK_KEY = "ack"
    const val PUBLICATION_KEY = "publication"
}

@Serializable data class BatchManifest(
    val protocolVersion: Int = 1,
    val batchId: String,
    val createdAt: Long,
    val sourceTitle: String,
    val cards: List<CardManifest>,
)
@Serializable data class CardManifest(
    val index: Int,
    val title: String,
    val questionNumber: String,
    val questionPage: Int,
    val assetKey: String,
    val sha256: String,
    val byteCount: Long,
)
@Serializable data class DeliveryAck(
    val protocolVersion: Int = 1,
    val batchId: String,
    val manifestSha256: String,
    val publicationToken: String,
    val cardCount: Int,
    val watchNodeId: String,
    val receivedAt: Long,
)

object WireCodec {
    private val json = Json { ignoreUnknownKeys = false; isLenient = false; encodeDefaults = true }
    private val safe = Regex("[A-Za-z0-9_-]{1,100}")
    private val sha = Regex("[0-9a-f]{64}")
    fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
    fun encodeBatch(batch: BatchManifest): ByteArray {
        validate(batch)
        return encode(json.encodeToString(batch))
    }
    fun decodeBatch(bytes: ByteArray): BatchManifest {
        checkSize(bytes)
        return json.decodeFromString<BatchManifest>(strictUtf8(bytes)).also(::validate)
    }
    fun encodeAck(ack: DeliveryAck): ByteArray {
        validate(ack)
        return encode(json.encodeToString(ack))
    }
    fun decodeAck(bytes: ByteArray): DeliveryAck {
        checkSize(bytes)
        return json.decodeFromString<DeliveryAck>(strictUtf8(bytes)).also(::validate)
    }
    fun validate(batch: BatchManifest) {
        require(batch.protocolVersion == TransferProtocol.VERSION) { "Неподдерживаемая версия передачи" }
        require(safe.matches(batch.batchId)) { "Некорректный идентификатор комплекта" }
        require(batch.createdAt > 0 && batch.sourceTitle.length <= 500)
        require(batch.cards.size in 1..TransferProtocol.MAX_CARDS)
        require(batch.cards.map { it.index }.sorted() == (1..batch.cards.size).toList())
        require(batch.cards.map { it.assetKey }.distinct().size == batch.cards.size)
        require(batch.cards.sumOf { it.byteCount } <= TransferProtocol.MAX_BATCH_BYTES.toLong())
        batch.cards.forEach {
            require(it.title.length <= 1000 && it.questionNumber.length <= 100 && it.questionPage in 1..TransferProtocol.MAX_CARDS)
            require(safe.matches(it.assetKey) && sha.matches(it.sha256))
            require(it.byteCount in 1..TransferProtocol.MAX_CARD_BYTES.toLong())
        }
    }
    fun validate(ack: DeliveryAck) {
        require(ack.protocolVersion == TransferProtocol.VERSION)
        require(safe.matches(ack.batchId) && safe.matches(ack.watchNodeId) && safe.matches(ack.publicationToken))
        require(sha.matches(ack.manifestSha256))
        require(ack.cardCount in 1..TransferProtocol.MAX_CARDS && ack.receivedAt > 0)
    }
    private fun checkSize(bytes: ByteArray) { require(bytes.size in 1..TransferProtocol.MAX_METADATA_BYTES) }
    private fun encode(value: String): ByteArray = value.toByteArray(Charsets.UTF_8).also(::checkSize)
    private fun strictUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (error: java.nio.charset.CharacterCodingException) {
        throw IllegalArgumentException("Повреждённая кодировка метаданных", error)
    }
}
