package com.watchai.app.wear

import android.app.Application
import android.net.Uri
import com.watchai.app.database.WearTransfer
import com.watchai.app.database.WearTransferStatus
import com.watchai.protocol.DeliveryAck
import com.watchai.protocol.TransferProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WearAckVerifierTest {
    private val batch = "228c80e7-cb88-4eb7-a4ad-cd1b34c0cad3"
    private val hash = "a".repeat(64)
    private val transfer = WearTransfer(jobId = 1, batchId = batch, createdAt = 1,
        status = WearTransferStatus.SYNCING, manifestSha256 = hash)
    private val ack = DeliveryAck(batchId = batch, manifestSha256 = hash, cardCount = 3,
        watchNodeId = "watch123", receivedAt = 10, publicationToken = batch)
    private val uri = Uri.parse("wear://watch123${TransferProtocol.ACK_PREFIX}$batch/watch123")

    @Test fun verifiedWatchReceiptIsAccepted() {
        assertTrue(WearAckVerifier.matches(uri, transfer, 3, ack))
    }

    @Test fun localApiAcceptanceCannotPretendToBeWatchDelivery() {
        assertFalse(WearAckVerifier.matches(uri, transfer.copy(manifestSha256 = null), 3, ack))
        assertFalse(WearAckVerifier.matches(uri, transfer.copy(status = WearTransferStatus.QUEUED), 3, ack))
    }

    @Test fun hashAndCountMustMatchTheCompleteBatch() {
        assertFalse(WearAckVerifier.matches(uri, transfer, 3, ack.copy(manifestSha256 = "b".repeat(64))))
        assertFalse(WearAckVerifier.matches(uri, transfer, 4, ack))
        assertFalse(WearAckVerifier.matches(uri, transfer, 0, ack.copy(cardCount = 0)))
    }

    @Test fun nodeMustMatchActualDataItemOwnerAndPath() {
        assertFalse(WearAckVerifier.matches(Uri.parse(uri.toString().replace("wear://watch123", "wear://other")), transfer, 3, ack))
        assertFalse(WearAckVerifier.matches(Uri.parse(uri.toString() + "/extra"), transfer, 3, ack))
        assertFalse(WearAckVerifier.matches(uri, transfer, 3, ack.copy(watchNodeId = "other")))
    }

    @Test fun deletedBatchCannotBeResurrectedByLateAcknowledgement() {
        assertFalse(WearAckVerifier.matches(uri, transfer.copy(status = WearTransferStatus.DELETING), 3, ack))
        assertFalse(WearAckVerifier.matches(uri, transfer, 3, ack.copy(batchId = "86eedff1-05f8-4652-ac77-493321f2d33c")))
        assertFalse(WearAckVerifier.matches(uri, transfer, 3, ack.copy(protocolVersion = 2)))
    }

    @Test fun priorAcknowledgementCannotConfirmAnExplicitResendWithTheSameImageHash() {
        val republished = transfer.copy(publicationToken = "86eedff1-05f8-4652-ac77-493321f2d33c")
        assertFalse(WearAckVerifier.matches(uri, republished, 3, ack))
        assertTrue(WearAckVerifier.matches(uri, republished, 3, ack.copy(publicationToken = republished.publicationToken)))
    }

    @Test fun automaticRetryPreservesThePublicationChallengeAndAcceptsItsReceipt() {
        val automaticRetry = transfer.copy(status = WearTransferStatus.SENDING, attempts = transfer.attempts + 1)
        assertEquals(transfer.publicationToken, automaticRetry.publicationToken)
        assertTrue(WearAckVerifier.matches(uri, automaticRetry, 3, ack))
    }
}
