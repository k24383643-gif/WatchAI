package com.watchai.app.wear

import com.watchai.protocol.BatchManifest
import com.watchai.protocol.CardManifest
import com.watchai.protocol.TransferProtocol
import com.watchai.protocol.WireCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WearMetadataBudgetTest {
    @Test fun maximum100CardBatchWithMultibyteTitlesFitsMetadataBudget() {
        val title = WatchSyncCoordinator.compactMetadata("漢".repeat(1000), 64)
        val question = WatchSyncCoordinator.compactMetadata("漢".repeat(100), 24)
        val batch = BatchManifest(batchId = "228c80e7-cb88-4eb7-a4ad-cd1b34c0cad3", createdAt = 1,
            sourceTitle = WatchSyncCoordinator.compactMetadata("漢".repeat(500), 120),
            cards = (1..100).map { CardManifest(it, title, question, 100, "card_$it", "a".repeat(64), 100) })
        val bytes = WireCodec.encodeBatch(batch)
        assertTrue(bytes.size < TransferProtocol.MAX_METADATA_BYTES)
        assertEquals(100, WireCodec.decodeBatch(bytes).cards.size)
    }

    @Test fun controlCharactersCannotExpandIntoAnOversizedEscapedPayload() {
        assertEquals("a b", WatchSyncCoordinator.compactMetadata("a\u0001b", 64))
        assertEquals("a", WatchSyncCoordinator.compactMetadata("a\uD83D\uDE00", 2))
    }
}
