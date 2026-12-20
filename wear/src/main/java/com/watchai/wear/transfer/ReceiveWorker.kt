package com.watchai.wear.transfer

import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.watchai.protocol.DeliveryAck
import com.watchai.protocol.TransferProtocol
import com.watchai.protocol.WireCodec
import com.watchai.wear.storage.WatchStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

class ReceiveWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val store = WatchStore.get(context)
    private val client = Wearable.getDataClient(context)

    override suspend fun doWork(): Result = receiveMutex.withLock {
        try {
            var failed = false
            // Explicit deletions must survive process death, even after the DataItem vanished.
            store.state.value.events.toList().forEach { event ->
                val uri = Uri.parse(event.uri)
                val id = batchId(uri)
                if (id == null) { store.finishEvent(event); return@forEach }
                // Read current replicated state even for DELETE: an old deletion event must not
                // erase a batch that was recreated before this durable worker ran.
                try {
                    val item = client.getDataItem(uri).await()
                    if (item != null) receive(item) else store.deleteBatch(id)
                    store.finishEvent(event)
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) { failed = true }
            }
            // Startup and periodic recovery recovers updates for which no listener event survived.
            val items = client.getDataItems(Uri.parse("wear://*${TransferProtocol.BATCH_PREFIX}"), DataClient.FILTER_PREFIX).await()
            try {
                for (item in items) {
                    try { receive(item) }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) { failed = true }
                }
            } finally { items.release() }
            if (failed) {
                store.status("Передача не завершена. Ожидаем повторную попытку.")
                if (runAttemptCount < 5) Result.retry() else Result.success()
            } else Result.success()
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) {
            store.status("Нет связи с сервисом часов. Повторим при восстановлении.")
            if (runAttemptCount < 5) Result.retry() else Result.success()
        }
    }

    private suspend fun receive(item: DataItem) {
        val id = batchId(item.uri) ?: return
        if (store.isSuppressed(id)) return
        val map = DataMapItem.fromDataItem(item).dataMap
        val metadata = requireNotNull(map.getByteArray(TransferProtocol.MANIFEST_KEY))
        val publicationToken = requireNotNull(map.getString(TransferProtocol.PUBLICATION_KEY))
        require(Regex("[A-Za-z0-9_-]{1,100}").matches(publicationToken)) { "Некорректная публикация комплекта" }
        val newlyCommitted = ReceiveEngine(store).receive(id, metadata, openAsset = { card ->
                val asset = requireNotNull(map.getAsset(card.assetKey))
                val fd = client.getFdForAsset(asset).await()
                try {
                    val input = requireNotNull(fd.inputStream)
                    object : java.io.FilterInputStream(input) {
                        override fun close() { try { super.close() } finally { fd.release() } }
                    }
                } catch (error: Exception) { fd.release(); throw error }
            }, acknowledge = { saved ->
                val node = Wearable.getNodeClient(applicationContext).localNode.await().id
                val ack = DeliveryAck(batchId = id, manifestSha256 = saved.manifestSha256, cardCount = saved.manifest.cards.size,
                    publicationToken = publicationToken, watchNodeId = node, receivedAt = saved.receivedAt)
                val request = PutDataMapRequest.create("${TransferProtocol.ACK_PREFIX}$id/$node")
                request.dataMap.putByteArray(TransferProtocol.ACK_KEY, WireCodec.encodeAck(ack))
                client.putDataItem(request.asPutDataRequest().setUrgent()).await()
            })
        if (newlyCommitted) CardNotifications.show(applicationContext, requireNotNull(store.existing(id)).manifest.cards.size)
    }
    private fun batchId(uri: Uri): String? {
        val path = uri.path ?: return null
        if (!path.startsWith(TransferProtocol.BATCH_PREFIX)) return null
        return path.removePrefix(TransferProtocol.BATCH_PREFIX).takeIf { Regex("[A-Za-z0-9_-]{1,100}").matches(it) }
    }
    companion object { private val receiveMutex = Mutex() }
}
