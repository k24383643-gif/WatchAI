package com.watchai.app.wear

import android.net.Uri
import com.watchai.app.database.WearTransfer
import com.watchai.app.database.WearTransferStatus
import com.watchai.protocol.DeliveryAck
import com.watchai.protocol.TransferProtocol

internal object WearAckVerifier {
    fun matches(uri: Uri, transfer: WearTransfer, cardCount: Int, ack: DeliveryAck): Boolean =
        uri.scheme == "wear" && uri.host == ack.watchNodeId &&
            uri.path == TransferProtocol.ACK_PREFIX + transfer.batchId + "/" + ack.watchNodeId &&
            ack.protocolVersion == TransferProtocol.VERSION && ack.batchId == transfer.batchId &&
            ack.publicationToken == transfer.publicationToken &&
            transfer.manifestSha256 != null && ack.manifestSha256 == transfer.manifestSha256 &&
            cardCount > 0 && ack.cardCount == cardCount &&
            transfer.status in setOf(WearTransferStatus.SENDING, WearTransferStatus.SYNCING, WearTransferStatus.DELIVERED)
}
