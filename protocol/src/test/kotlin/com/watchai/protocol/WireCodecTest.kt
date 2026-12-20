package com.watchai.protocol

import org.junit.Assert.*
import org.junit.Test

class WireCodecTest {
    private val bytes = byteArrayOf(1, 2, 3)
    private fun batch() = BatchManifest(batchId = "b-12_ab", createdAt = 1, sourceTitle = "Математика", cards = listOf(
        CardManifest(1, "Теорема", "32", 1, "card1", WireCodec.digest(bytes), bytes.size.toLong())))
    @Test fun roundTripsCyrillicBatch() { assertEquals(batch(), WireCodec.decodeBatch(WireCodec.encodeBatch(batch()))) }
    @Test fun acknowledgementRoundTrip() {
        val ack = DeliveryAck(batchId = "b-12_ab", manifestSha256 = WireCodec.digest(bytes), publicationToken = "publication-2", cardCount = 1, watchNodeId = "node_2", receivedAt = 2)
        assertEquals(ack, WireCodec.decodeAck(WireCodec.encodeAck(ack)))
    }
    @Test fun digestIsStandard() { assertEquals("039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81", WireCodec.digest(bytes)) }
    @Test fun rejectsTraversal() { rejected { WireCodec.encodeBatch(batch().copy(batchId = "../outside")) } }
    @Test fun rejectsUnknownVersion() { rejected { WireCodec.encodeBatch(batch().copy(protocolVersion = 2)) } }
    @Test fun rejectsDuplicateIndices() { val card = batch().cards.first(); rejected { WireCodec.encodeBatch(batch().copy(cards = listOf(card, card.copy(assetKey="card2")))) } }
    @Test fun rejectsDuplicateAssets() { val card = batch().cards.first(); rejected { WireCodec.encodeBatch(batch().copy(cards = listOf(card, card.copy(index=2)))) } }
    @Test fun rejectsOversizedCard() { rejected { WireCodec.encodeBatch(batch().copy(cards = listOf(batch().cards.first().copy(byteCount = TransferProtocol.MAX_CARD_BYTES + 1L)))) } }
    @Test fun rejectsOversizedBatch() {
        val card = batch().cards.first(); rejected { WireCodec.encodeBatch(batch().copy(cards = (1..7).map { card.copy(index=it, assetKey="c$it", byteCount=TransferProtocol.MAX_CARD_BYTES.toLong()) })) }
    }
    @Test fun rejectsMalformedAndOversizedMetadata() { rejected { WireCodec.decodeBatch("{broken}".toByteArray()) }; rejected { WireCodec.decodeBatch(ByteArray(65537)) } }
    @Test fun rejectsInvalidUtf8() { rejected { WireCodec.decodeBatch(byteArrayOf(0xc0.toByte(), 0x80.toByte())) } }
    @Test fun rejectsWrongShaAndAckPath() { rejected { WireCodec.encodeBatch(batch().copy(cards=listOf(batch().cards.first().copy(sha256="x")))) }; rejected { WireCodec.encodeAck(DeliveryAck(batchId="b",manifestSha256=WireCodec.digest(bytes),publicationToken="pub-1",cardCount=1,watchNodeId="../x",receivedAt=1)) } }
    @Test fun rejectsMissingPublicationInRetainedLegacyAck() {
        val old="""{"protocolVersion":1,"batchId":"b","manifestSha256":"${WireCodec.digest(bytes)}","cardCount":1,"watchNodeId":"node","receivedAt":1}"""
        rejected { WireCodec.decodeAck(old.toByteArray()) }
    }
    @Test fun rejectsInvalidPublicationToken() {
        rejected { WireCodec.encodeAck(DeliveryAck(batchId="b",manifestSha256=WireCodec.digest(bytes),publicationToken="../stale",cardCount=1,watchNodeId="node",receivedAt=1)) }
        rejected { WireCodec.encodeAck(DeliveryAck(batchId="b",manifestSha256=WireCodec.digest(bytes),publicationToken="",cardCount=1,watchNodeId="node",receivedAt=1)) }
    }
    @Test fun differentPublicationsKeepDistinctAcknowledgementsForTheSameManifest() {
        val first=DeliveryAck(batchId="b",manifestSha256=WireCodec.digest(bytes),publicationToken="pub-first",cardCount=1,watchNodeId="node",receivedAt=1)
        val second=first.copy(publicationToken="pub-second")
        assertNotEquals(WireCodec.decodeAck(WireCodec.encodeAck(first)).publicationToken, WireCodec.decodeAck(WireCodec.encodeAck(second)).publicationToken)
        assertEquals(first.manifestSha256,second.manifestSha256)
    }
    private fun rejected(block: () -> Unit) { try { block(); fail("Accepted invalid wire data") } catch (_: IllegalArgumentException) { } }
}
