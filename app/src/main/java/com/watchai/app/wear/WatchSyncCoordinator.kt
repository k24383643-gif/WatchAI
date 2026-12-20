package com.watchai.app.wear

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.room.withTransaction
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.watchai.app.AppGraph
import com.watchai.app.database.JobStatus
import com.watchai.app.database.OutputCard
import com.watchai.app.database.WearTransfer
import com.watchai.app.database.WearTransferStatus
import com.watchai.app.database.completeJobWithReplacement
import com.watchai.app.storage.ImageSaver
import com.watchai.protocol.BatchManifest
import com.watchai.protocol.CardManifest
import com.watchai.protocol.TransferProtocol
import com.watchai.protocol.WireCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

data class WatchLinkStatus(val message: String, val connected: Boolean = false, val watchName: String? = null)

/**
 * Persistent phone outbox. Play services owns disconnected-device buffering after putDataItem.
 * There is deliberately no Internet constraint: the Data Layer can use Bluetooth offline.
 */
class WatchSyncCoordinator(private val context: Context, private val graph: AppGraph) {
    private val dao get() = graph.db.dao()
    private val wm get() = WorkManager.getInstance(context)
    private val gate = Mutex()
    private val mutableStatus = MutableStateFlow(WatchLinkStatus("Проверяется связь с часами…"))
    val status: StateFlow<WatchLinkStatus> = mutableStatus.asStateFlow()

    fun start() {
        wm.enqueueUniquePeriodicWork(RECOVERY_NAME, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WatchRecoveryWorker>(15, TimeUnit.MINUTES).build())
        graph.scope.launch { recover() }
    }

    /** Completion and outbox insertion share one Room transaction, including after process death. */
    suspend fun completeJob(jobId: Long, expectedCards: Int? = null) = withContext(Dispatchers.IO) {
        val automatic = graph.settings.current().directWatchSync
        // Publishing uses the same gate: an old in-flight publisher cannot undo DELETING.
        val replacedId = gate.withLock {
            graph.db.completeJobWithReplacement(jobId, if (automatic) newTransfer(jobId) else null, expectedCards)
        }
        if (automatic) scheduleSafely(jobId)
        if (replacedId != null) {
            scheduleRecovery(context)
            cleanupReplacedOutputs()
        }
    }

    suspend fun queueJob(jobId: Long) = withContext(Dispatchers.IO) {
        if (!graph.settings.current().directWatchSync) return@withContext
        gate.withLock {
            val job = dao.getJob(jobId) ?: return@withLock
            if (job.hidden || job.status != JobStatus.DONE || dao.outputsForJob(jobId).isEmpty()) return@withLock
            dao.insertTransfer(newTransfer(jobId))
            scheduleSafely(jobId)
        }
    }

    suspend fun refreshStatus() = withContext(Dispatchers.IO) {
        try {
            withTimeout(20_000) {
                requireDataLayer()
                val capable = Wearable.getCapabilityClient(context)
                    .getCapability(TransferProtocol.CAPABILITY, CapabilityClient.FILTER_REACHABLE).await().nodes
                val watch = capable.sortedWith(compareByDescending<com.google.android.gms.wearable.Node> { it.isNearby }
                    .thenBy { it.displayName }).firstOrNull()
                mutableStatus.value = if (watch != null) {
                    WatchLinkStatus("Подключено: ${watch.displayName}", connected = true, watchName = watch.displayName)
                } else {
                    val connected = Wearable.getNodeClient(context).connectedNodes.await()
                    if (connected.isNotEmpty()) WatchLinkStatus("Установите и откройте Watch AI на подключённых часах")
                    else WatchLinkStatus("Часы недоступны. Карточки будут переданы после подключения")
                }
            }
        } catch (e: CancellationException) {
            if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            mutableStatus.value = WatchLinkStatus("Часы пока не отвечают. Проверьте Bluetooth и Galaxy Wearable")
        } catch (_: Exception) {
            mutableStatus.value = WatchLinkStatus("Data Layer недоступен. Проверьте Google Play services и подключение часов")
        }
    }

    /** Manual retry is bounded again; automatic recovery never resets exhausted attempt counters. */
    suspend fun retryPending() = withContext(Dispatchers.IO) {
        gate.withLock {
            dao.allTransfers().filter { it.status !in setOf(WearTransferStatus.DELIVERED, WearTransferStatus.DELETING) }.forEach {
                dao.updateTransfer(it.copy(status = WearTransferStatus.QUEUED, attempts = 0, error = null, updatedAt = now(),
                    publicationToken = UUID.randomUUID().toString(), deliveredAt = null))
                scheduleSafely(it.jobId, force = true)
            }
        }
        refreshStatus()
    }

    /** Explicitly sends existing gallery results; startup never scans historical DONE jobs. */
    suspend fun resendAll() = withContext(Dispatchers.IO) {
        gate.withLock {
            dao.completedJobsWithOutputs().forEach { jobId ->
                val previous = dao.getTransfer(jobId)
                if (previous?.status == WearTransferStatus.DELETING) return@forEach
                if (previous == null) dao.insertTransfer(newTransfer(jobId))
                else dao.updateTransfer(previous.copy(status = WearTransferStatus.QUEUED, attempts = 0, error = null,
                    deliveredAt = null, updatedAt = now(), publicationToken = UUID.randomUUID().toString()))
                scheduleSafely(jobId, force = true)
            }
        }
        refreshStatus()
    }

    /** Deletion is durable even with no connected watch or temporarily unavailable Play services. */
    suspend fun clearTransfers() = withContext(Dispatchers.IO) {
        gate.withLock { dao.markTransfersForDeletion() }
        wm.cancelAllWorkByTag(PUBLISH_TAG).result.get()
        scheduleRecovery(context)
    }

    internal suspend fun recover() {
        graph.queue.recoverEditedAnswers()
        reconcileAcknowledgements()
        gate.withLock {
            dao.pendingTransfers().forEach {
                if (it.status == WearTransferStatus.DELETING) deleteTransfer(it) else scheduleSafely(it.jobId)
            }
        }
        cleanupReplacedOutputs()
        refreshStatus()
    }

    /** The replacement relation is the durable cleanup journal; only successfully replaced sets qualify. */
    internal suspend fun cleanupReplacedOutputs() = withContext(Dispatchers.IO) {
        dao.replacedJobsAwaitingCleanup().forEach { old ->
            dao.outputsForJob(old.id).forEach { card ->
                try {
                    if (deleteOwnedOutput(card, old.uri)) dao.deleteOutput(card.id)
                    else graph.log.event("REPLACED_OUTPUT_CLEANUP_DEFERRED", old.id)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { graph.log.event("REPLACED_OUTPUT_CLEANUP_DEFERRED", old.id) }
            }
        }
    }

    private fun deleteOwnedOutput(card: OutputCard, originalUri: String): Boolean {
        val uri = Uri.parse(card.uri)
        if (card.uri == originalUri || uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY ||
            !uri.path.orEmpty().contains("/images/media/")) return false
        val resolver = context.contentResolver
        val columns = arrayOf(MediaStore.Images.Media.OWNER_PACKAGE_NAME, MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DISPLAY_NAME)
        val cursor = resolver.query(uri, columns, null, null, null) ?: return false
        val metadata = cursor.use {
            if (cursor.moveToFirst()) Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2)) else null
        } ?: return true // Already absent after a crash between MediaStore deletion and Room deletion.
        if (!isOwnedReplacementOutput(context.packageName, card.displayName, metadata.first, metadata.second, metadata.third)) return false
        val where = "${MediaStore.Images.Media.OWNER_PACKAGE_NAME}=? AND ${MediaStore.Images.Media.RELATIVE_PATH}=? AND ${MediaStore.Images.Media.DISPLAY_NAME}=?"
        val deleted = resolver.delete(uri, where, arrayOf(context.packageName, ImageSaver.ALBUM_PATH, card.displayName))
        if (deleted > 0) return true
        return resolver.query(uri, arrayOf(MediaStore.Images.Media._ID), null, null, null)?.use { !it.moveToFirst() } ?: false
    }

    /** true = work is finished, false = transient failure with retry budget remaining. */
    internal suspend fun publish(jobId: Long): Boolean = withContext(Dispatchers.IO) { gate.withLock {
        val original = dao.getTransfer(jobId) ?: return@withLock true
        if (original.status in setOf(WearTransferStatus.DELIVERED, WearTransferStatus.DELETING, WearTransferStatus.SYNCING,
                WearTransferStatus.ERROR)) return@withLock true
        if (original.attempts >= MAX_ATTEMPTS) {
            dao.setTransferStatus(jobId, WearTransferStatus.ERROR, "Попытки передачи исчерпаны. Нажмите «Повторить отправку»")
            return@withLock true
        }
        val transfer = original.copy(status = WearTransferStatus.SENDING, attempts = original.attempts + 1, error = null, updatedAt = now())
        dao.updateTransfer(transfer)
        try {
            val job = dao.getJob(jobId) ?: throw PermanentTransferException("Исходная запись удалена")
            if (job.hidden) throw PermanentTransferException("История этой фотографии очищена")
            val cards = dao.outputsForJob(jobId)
            if (cards.isEmpty()) throw PermanentTransferException("Нет готовых карточек для передачи")
            if (cards.size > TransferProtocol.MAX_CARDS) throw PermanentTransferException("Слишком много карточек для одной передачи")
            val request = PutDataMapRequest.create(TransferProtocol.BATCH_PREFIX + transfer.batchId)
            var total = 0L
            val cardManifests = cards.mapIndexed { index, card ->
                val bytes = readCard(Uri.parse(card.uri))
                total += bytes.size
                if (total > TransferProtocol.MAX_BATCH_BYTES) throw PermanentTransferException("Комплект превышает 24 МБ. Уменьшите число карточек")
                val assetKey = "card_${index + 1}"
                request.dataMap.putAsset(assetKey, Asset.createFromBytes(bytes))
                CardManifest(index = index + 1, title = compactMetadata(card.title, 64), questionNumber = compactMetadata(card.questionNumber, 24),
                    questionPage = card.questionPage, assetKey = assetKey, sha256 = WireCodec.digest(bytes), byteCount = bytes.size.toLong())
            }
            val manifest = BatchManifest(batchId = transfer.batchId, createdAt = transfer.createdAt,
                sourceTitle = compactMetadata(job.displayName, 120), cards = cardManifests)
            val metadata = WireCodec.encodeBatch(manifest)
            dao.updateTransfer(transfer.copy(manifestSha256 = WireCodec.digest(metadata), updatedAt = now()))
            request.dataMap.putByteArray(TransferProtocol.MANIFEST_KEY, metadata)
            // Automatic retries retain the challenge. Explicit resend creates a fresh challenge.
            request.dataMap.putString(TransferProtocol.PUBLICATION_KEY, transfer.publicationToken)
            withTimeout(90_000) {
                requireDataLayer()
                Wearable.getDataClient(context).putDataItem(request.asPutDataRequest().setUrgent()).await()
            }
            dao.setTransferStatus(jobId, WearTransferStatus.SYNCING)
            graph.log.event("WATCH_BATCH_ACCEPTED")
            true
        } catch (e: CancellationException) {
            if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            transferFailure(transfer, "Превышено время передачи в Data Layer. Проверьте Google Play services", permanent = false)
        } catch (e: Exception) {
            val message = when (e) {
                is PermanentTransferException -> e.message ?: "Некорректный комплект карточек"
                is FileNotFoundException, is SecurityException -> "PNG недоступен: файл удалён или отозван доступ"
                is IllegalArgumentException -> "Комплект карточек не соответствует формату передачи"
                else -> "Не удалось передать карточки в Data Layer. Проверьте Google Play services и повторите"
            }
            transferFailure(transfer, message, e is PermanentTransferException || e is FileNotFoundException ||
                e is SecurityException || e is IllegalArgumentException)
        }
    } }

    private suspend fun transferFailure(transfer: WearTransfer, message: String, permanent: Boolean): Boolean {
        val finished = permanent || transfer.attempts >= MAX_ATTEMPTS
        dao.setTransferStatus(transfer.jobId, if (finished) WearTransferStatus.ERROR else WearTransferStatus.QUEUED, message)
        graph.log.event(if (finished) "WATCH_TRANSFER_FAILED" else "WATCH_TRANSFER_RETRY")
        return finished
    }

    internal suspend fun acceptAcknowledgement(uri: Uri) = withContext(Dispatchers.IO) {
        if (uri.scheme != "wear" || uri.host.isNullOrBlank() || !uri.path.orEmpty().startsWith(TransferProtocol.ACK_PREFIX)) return@withContext
        val item = withTimeout(20_000) { Wearable.getDataClient(context).getDataItem(uri).await() } ?: return@withContext
        val bytes = DataMapItem.fromDataItem(item).dataMap.getByteArray(TransferProtocol.ACK_KEY) ?: return@withContext
        val ack = runCatching { WireCodec.decodeAck(bytes) }.getOrNull() ?: return@withContext
        gate.withLock {
            val transfer = dao.transferForBatch(ack.batchId) ?: return@withLock
            val count = dao.outputsForJob(transfer.jobId).size
            if (!WearAckVerifier.matches(uri, transfer, count, ack)) return@withLock
            val watchName = runCatching { Wearable.getNodeClient(context).connectedNodes.await()
                .firstOrNull { it.id == ack.watchNodeId }?.displayName }.getOrNull() ?: "Galaxy Watch"
            dao.updateTransfer(transfer.copy(status = WearTransferStatus.DELIVERED, error = null,
                updatedAt = now(), deliveredAt = now(), watchName = watchName))
            graph.log.event("WATCH_BATCH_DELIVERED")
        }
    }

    private suspend fun reconcileAcknowledgements() {
        try {
            val uris = withTimeout(20_000) {
                requireDataLayer()
                val buffer = Wearable.getDataClient(context)
                    .getDataItems(Uri.parse("wear://*${TransferProtocol.ACK_PREFIX}"), DataClient.FILTER_PREFIX).await()
                try { buffer.map { it.uri } } finally { buffer.release() }
            }
            uris.forEach { acceptAcknowledgement(it) }
        } catch (e: CancellationException) {
            if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
        } catch (_: Exception) { /* Outbox remains durable; listener or the next recovery reconciles it. */ }
    }

    private suspend fun deleteTransfer(transfer: WearTransfer) {
        try {
            withTimeout(30_000) {
                requireDataLayer()
                val client = Wearable.getDataClient(context)
                client.deleteDataItems(Uri.parse("wear://*${TransferProtocol.BATCH_PREFIX}${transfer.batchId}"), DataClient.FILTER_LITERAL).await()
                client.deleteDataItems(Uri.parse("wear://*${TransferProtocol.ACK_PREFIX}${transfer.batchId}/"), DataClient.FILTER_PREFIX).await()
            }
            dao.removeDeletedTransfer(transfer.jobId)
        } catch (e: CancellationException) {
            if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
        } catch (_: Exception) { /* Keep DELETING until a later recovery succeeds. */ }
    }

    private suspend fun requireDataLayer() {
        GoogleApiAvailability.getInstance().checkApiAvailability(Wearable.getDataClient(context)).await()
    }

    private fun readCard(uri: Uri): ByteArray {
        val input = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
        val bytes = input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                if (output.size().toLong() + read > TransferProtocol.MAX_CARD_BYTES) throw PermanentTransferException("Карточка превышает 4 МБ")
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        }
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        if (bytes.size < png.size || !bytes.copyOfRange(0, png.size).contentEquals(png))
            throw PermanentTransferException("Карточка повреждена или не является PNG")
        return bytes
    }

    private suspend fun scheduleSafely(jobId: Long, force: Boolean = false) {
        val transfer = dao.getTransfer(jobId) ?: return
        if (transfer.status !in setOf(WearTransferStatus.QUEUED, WearTransferStatus.SENDING)) return
        try {
            wm.enqueueUniqueWork("watch-ai-publish-${transfer.batchId}", if (force) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<WatchPublishWorker>().setInputData(workDataOf(JOB_ID to jobId))
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).addTag(PUBLISH_TAG).build()).result.get()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { graph.log.event("WATCH_SCHEDULE_DEFERRED") }
    }

    private fun newTransfer(jobId: Long) = WearTransfer(jobId = jobId, batchId = UUID.randomUUID().toString(), createdAt = now())
    private fun now() = System.currentTimeMillis()
    private class PermanentTransferException(message: String) : IOException(message)

    companion object {
        const val JOB_ID = "job_id"
        const val ACK_URI = "ack_uri"
        const val PUBLISH_TAG = "watch-ai-wear-publish"
        const val RECOVERY_NAME = "watch-ai-wear-recovery-periodic"
        private const val MAX_ATTEMPTS = 5

        /** Full titles remain in PNG; compact metadata fits 100 cards inside the DataMap payload budget. */
        internal fun compactMetadata(value: String, limit: Int): String = value.take(limit)
            .map { if (it.code < 0x20) ' ' else it }.joinToString("").let {
                if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it
            }

        internal fun isOwnedReplacementOutput(packageName: String, expectedName: String, owner: String?, path: String?, actualName: String?): Boolean =
            owner == packageName && path == ImageSaver.ALBUM_PATH && actualName == expectedName &&
                expectedName.startsWith("WA_") && expectedName.endsWith(".png")

        fun scheduleRecovery(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("watch-ai-wear-recovery-event", ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<WatchRecoveryWorker>().build())
        }
    }
}
