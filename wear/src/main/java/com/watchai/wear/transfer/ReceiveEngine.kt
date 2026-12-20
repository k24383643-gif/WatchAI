package com.watchai.wear.transfer

import com.watchai.protocol.BatchManifest
import com.watchai.protocol.CardManifest
import com.watchai.protocol.WireCodec
import com.watchai.wear.storage.StoredBatch
import com.watchai.wear.storage.WatchStore
import java.io.InputStream

/** Transport independent receive transaction, also exercised without Play services. */
class ReceiveEngine(private val store: WatchStore) {
    suspend fun receive(
        pathBatchId: String,
        metadata: ByteArray,
        openAsset: suspend (CardManifest) -> InputStream,
        acknowledge: suspend (StoredBatch) -> Unit,
    ): Boolean {
        val manifest: BatchManifest = WireCodec.decodeBatch(metadata)
        require(manifest.batchId == pathBatchId)
        if (store.isSuppressed(manifest.batchId)) return false
        val hash = WireCodec.digest(metadata)
        val prior = store.existing(manifest.batchId)
        require(prior == null || prior.manifestSha256 == hash) { "Повторный идентификатор с другим содержимым" }
        // A committed private PNG was decoded before the first commit. Recheck its exact bytes,
        // but avoid allocating hundreds of bitmaps on every periodic recovery pass.
        if (prior != null && manifest.cards.all { store.verifiedFile(manifest, it.index, validatePng = false) }) {
            acknowledge(prior)
            store.status("Все карточки доступны без телефона")
            return false
        }
        store.status("Получаем ${manifest.cards.size} карточек…")
        manifest.cards.sortedBy { it.index }.forEach { card ->
            if (!store.verifiedFile(manifest, card.index)) {
                openAsset(card).use { input -> store.writeCard(manifest, card.index, input) }
            }
        }
        val newlyCommitted = store.commit(manifest, hash)
        // The callback cannot run until every image plus the index survived the disk transaction.
        val saved = store.existing(manifest.batchId) ?: return false // user cleared concurrently
        acknowledge(saved)
        store.status("Все карточки доступны без телефона")
        return newlyCommitted
    }
}
