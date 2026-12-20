package com.watchai.app.wear

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.watchai.app.gemini.EnglishStoryRequest
import com.watchai.app.gemini.GeminiException
import com.watchai.app.gemini.StoryGenerator
import com.watchai.protocol.StoryReply
import com.watchai.protocol.StoryRequest
import com.watchai.protocol.StoryVocabulary
import com.watchai.protocol.StoryWire
import com.watchai.protocol.WireCodec
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** The paired watch sends a topic and revision. The phone owns vocabulary and the Gemini key. */
internal class WatchStorySync(
    private val context: Context,
    private val stories: StoryGenerator,
) {
    private val processGate = Mutex()
    private val pendingDirectory = File(context.noBackupFilesDir, "watch_story_pending")
    private val client get() = Wearable.getDataClient(context)

    suspend fun publishVocabulary(wordsText: String): StoryVocabulary = withContext(Dispatchers.IO) {
        val words = EnglishStoryRequest.parseVocabulary(wordsText).joinToString("\n")
        val vocabulary = StoryVocabulary(UUID.randomUUID().toString(), words, System.currentTimeMillis())
        put(StoryWire.VOCABULARY_PATH, StoryWire.encodeVocabulary(vocabulary))
        vocabulary
    }

    suspend fun readVocabulary(): StoryVocabulary? = withContext(Dispatchers.IO) {
        readVocabulary(localNodeId())
    }

    fun start() {
        val work = WorkManager.getInstance(context)
        work.enqueueUniquePeriodicWork(
            "watch-story-recovery-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WatchStoryRecoveryWorker>(15, TimeUnit.MINUTES).build(),
        )
        work.enqueueUniqueWork(
            "watch-story-recovery-startup", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<WatchStoryRecoveryWorker>().build(),
        )
    }

    suspend fun recover() = withContext(Dispatchers.IO) {
        processGate.withLock { prunePending() }
        val local = localNodeId()
        val buffer = withTimeout(SYNC_TIMEOUT_MS) {
            client.getDataItems(Uri.parse("wear://*${StoryWire.REQUEST_PATH}"), DataClient.FILTER_LITERAL).await()
        }
        val requests = try {
            buffer.mapNotNull { item ->
                val request = readRequest(item) ?: return@mapNotNull null
                if (request.targetPhoneNodeId == local) item.uri to request else null
            }
        } finally {
            buffer.release()
        }
        requests.forEach { (uri, request) -> enqueue(context, uri, request) }
    }

    suspend fun process(uri: Uri, id: String) = withContext(Dispatchers.IO) {
        processGate.withLock {
            if (!validSource(uri)) return@withLock
            val watchNodeId = requireNotNull(uri.host)
            val local = localNodeId()
            if (watchNodeId == local) return@withLock
            val request = currentRequest(uri, id, local) ?: return@withLock
            val resultPath = StoryWire.resultPath(watchNodeId)
            val journal = AtomicFile(File(pendingDirectory, "${identity(uri, id)}.json"))

            val published = itemPayload(ownUri(local, resultPath))?.let {
                runCatching { StoryWire.decodeReply(it) }.getOrNull()
            }
            if (published?.requestId == id) {
                journal.delete()
                return@withLock
            }

            val prepared = readPending(journal, id) ?: try {
                val vocabulary = readVocabulary(local)?.takeIf { it.id == request.vocabularyId }
                    ?: throw VocabularyChangedException()
                val result = stories.generate(vocabulary.words, request.topic) {
                    // A queued request may wait for another Gemini call. Recheck before every send.
                    if (currentRequest(uri, id, local) != request) throw ObsoleteStoryRequestException()
                    if (readVocabulary(local)?.id != request.vocabularyId) throw VocabularyChangedException()
                }
                StoryReply(id, text = result)
            } catch (_: ObsoleteStoryRequestException) {
                journal.delete()
                return@withLock
            } catch (_: VocabularyChangedException) {
                vocabularyChanged(id)
            } catch (error: GeminiException) {
                // GeminiException carries only app-authored UI messages, never raw responses or prompts.
                StoryReply(id, error = safeMessage(error.message))
            } catch (_: IllegalArgumentException) {
                StoryReply(id, error = "Не удалось прочитать слова или тему. Проверьте их и повторите.")
            }

            // Preserve a finished story before trying the Data Layer, so a failed publication need not
            // make another Gemini call. Storage is private and excluded from backup.
            var encoded = StoryWire.encodeReply(prepared)
            writePending(journal, encoded)
            prunePending()
            if (prepared.text != null && readVocabulary(local)?.id != request.vocabularyId) {
                encoded = StoryWire.encodeReply(vocabularyChanged(id))
                writePending(journal, encoded)
            }
            if (currentRequest(uri, id, local) != request) {
                journal.delete()
                return@withLock
            }
            put(resultPath, encoded)
            journal.delete()
        }
    }

    private suspend fun currentRequest(uri: Uri, id: String, local: String): StoryRequest? =
        itemPayload(uri)?.let { runCatching { StoryWire.decodeRequest(it) }.getOrNull() }?.takeIf {
            it.id == id && it.targetPhoneNodeId == local && StoryWire.isFresh(it.createdAt, System.currentTimeMillis())
        }

    private suspend fun readVocabulary(local: String): StoryVocabulary? =
        itemPayload(ownUri(local, StoryWire.VOCABULARY_PATH))?.let {
            runCatching { StoryWire.decodeVocabulary(it) }.getOrNull()
        }

    private suspend fun localNodeId(): String = withTimeout(SYNC_TIMEOUT_MS) {
        Wearable.getNodeClient(context).localNode.await().id
    }

    private suspend fun itemPayload(uri: Uri): ByteArray? {
        // Fully qualified literal query returns zero or one item, including the first-use empty case.
        val buffer = withTimeout(SYNC_TIMEOUT_MS) { client.getDataItems(uri, DataClient.FILTER_LITERAL).await() }
        return try {
            if (buffer.count != 1) null else buffer[0].takeIf { it.uri == uri }?.let(::payload)
        } finally {
            buffer.release()
        }
    }

    private suspend fun put(path: String, bytes: ByteArray) = withTimeout(SYNC_TIMEOUT_MS) {
        val request = PutDataMapRequest.create(path)
        request.dataMap.putByteArray(StoryWire.PAYLOAD_KEY, bytes)
        client.putDataItem(request.asPutDataRequest().setUrgent()).await()
        Unit
    }

    private fun readPending(file: AtomicFile, id: String): StoryReply? = runCatching {
        file.openRead().use { input ->
            val bytes = ByteArray(StoryWire.MAX_PAYLOAD_BYTES + 1)
            var size = 0
            while (size < bytes.size) {
                val read = input.read(bytes, size, bytes.size - size)
                if (read <= 0) break
                size += read
            }
            if (size > StoryWire.MAX_PAYLOAD_BYTES) null
            else StoryWire.decodeReply(bytes.copyOf(size)).takeIf { it.requestId == id }
        }
    }.getOrNull()

    private fun writePending(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun prunePending() {
        val limit = System.currentTimeMillis() - StoryWire.REQUEST_TTL_MS * 2
        pendingDirectory.listFiles()?.filter { JOURNAL_NAME.matches(it.name) }
            ?.sortedByDescending { it.lastModified() }
            ?.forEachIndexed { index, file -> if (index >= MAX_JOURNALS || file.lastModified() < limit) file.delete() }
    }

    companion object {
        internal const val REQUEST_URI = "story_request_uri"
        internal const val REQUEST_ID = "story_request_id"
        private const val SYNC_TIMEOUT_MS = 20_000L
        private const val MAX_JOURNALS = 64
        private val JOURNAL_NAME = Regex("[a-f0-9]{64}\\.json(?:\\.(?:new|bak))?")

        internal fun readRequest(item: DataItem): StoryRequest? {
            if (!validSource(item.uri)) return null
            return payload(item)?.let { runCatching { StoryWire.decodeRequest(it) }.getOrNull() }
        }

        internal fun enqueue(context: Context, uri: Uri, request: StoryRequest, waitForPersistence: Boolean = false) {
            if (!validSource(uri) || !StoryWire.isFresh(request.createdAt, System.currentTimeMillis())) return
            val work = OneTimeWorkRequestBuilder<WatchStoryWorker>()
                .setInputData(workDataOf(REQUEST_URI to uri.toString(), REQUEST_ID to request.id))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            val operation = WorkManager.getInstance(context).enqueueUniqueWork(
                "watch-story-request-${identity(uri, request.id)}", ExistingWorkPolicy.KEEP, work,
            )
            if (waitForPersistence) runCatching { operation.result.get(5, TimeUnit.SECONDS) }
        }

        internal fun validSource(uri: Uri): Boolean = uri.scheme == "wear" && uri.encodedPath == StoryWire.REQUEST_PATH &&
            uri.query == null && uri.fragment == null && !uri.host.isNullOrBlank() && uri.encodedAuthority == uri.host &&
            runCatching { StoryWire.resultPath(requireNotNull(uri.host)) }.isSuccess

        internal fun identity(uri: Uri, id: String): String = WireCodec.digest("$uri\n$id".toByteArray(Charsets.UTF_8))

        private fun payload(item: DataItem?): ByteArray? = item?.let {
            runCatching { DataMapItem.fromDataItem(it).dataMap.getByteArray(StoryWire.PAYLOAD_KEY) }.getOrNull()
        }

        private fun ownUri(node: String, path: String): Uri = Uri.Builder().scheme("wear").authority(node).path(path).build()

        private fun vocabularyChanged(id: String): StoryReply =
            StoryReply(id, error = "Слова на телефоне изменились. Обновите список на часах и повторите.")

        private fun safeMessage(message: String?): String = message?.filterNot(Char::isISOControl)?.take(240)
            ?.takeIf(String::isNotBlank) ?: "Не удалось создать рассказ. Повторите на часах."
    }

    private class ObsoleteStoryRequestException : Exception()
    private class VocabularyChangedException : Exception()
}
