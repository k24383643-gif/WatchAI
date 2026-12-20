package com.watchai.wear.transfer

import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.WearableListenerService
import com.watchai.protocol.TransferProtocol
import com.watchai.wear.storage.WatchStore

class CardListenerService : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        // This callback runs on a binder worker. Journal events synchronously before returning.
        // Assets stay in the replicated Data Layer; the durable WorkManager job reads them.
        events.forEach { event ->
            val uri = event.dataItem.uri
            if (uri.path?.startsWith(TransferProtocol.BATCH_PREFIX) == true) {
                WatchStore.get(this).recordEvent(uri.toString(), event.type == DataEvent.TYPE_DELETED)
            }
        }
        ReceiveScheduler.enqueue(this, waitForPersistence = true)
    }
}
