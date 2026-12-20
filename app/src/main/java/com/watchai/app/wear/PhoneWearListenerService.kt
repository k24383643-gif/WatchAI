package com.watchai.app.wear

import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.WearableListenerService
import com.watchai.protocol.TransferProtocol
import com.watchai.protocol.WireCodec
import java.util.concurrent.TimeUnit

/** Callback only persists work; it does not launch a coroutine tied to the short service lifetime. */
class PhoneWearListenerService : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        events.forEach { event ->
            val uri = event.dataItem.uri
            if (event.type == DataEvent.TYPE_CHANGED && uri.path.orEmpty().startsWith(TransferProtocol.ACK_PREFIX)) {
                val value = uri.toString()
                WorkManager.getInstance(this).enqueueUniqueWork("watch-ai-ack-${WireCodec.digest(value.toByteArray())}",
                    ExistingWorkPolicy.APPEND_OR_REPLACE, OneTimeWorkRequestBuilder<WatchAckWorker>()
                        .setInputData(workDataOf(WatchSyncCoordinator.ACK_URI to value))
                        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
            }
        }
    }

    override fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
        if (capabilityInfo.name == TransferProtocol.CAPABILITY) WatchSyncCoordinator.scheduleRecovery(this)
    }

    override fun onPeerConnected(peer: Node) { WatchSyncCoordinator.scheduleRecovery(this) }
    override fun onPeerDisconnected(peer: Node) { WatchSyncCoordinator.scheduleRecovery(this) }
}
