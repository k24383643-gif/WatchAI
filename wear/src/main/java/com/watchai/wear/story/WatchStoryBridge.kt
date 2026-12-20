package com.watchai.wear.story

import android.content.Context
import android.net.Uri
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.watchai.protocol.StoryReply
import com.watchai.protocol.StoryRequest
import com.watchai.protocol.StoryVocabulary
import com.watchai.protocol.StoryWire
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal data class PhoneVocabulary(val phoneNodeId: String, val value: StoryVocabulary)

internal data class WatchStorySnapshot(
    val vocabulary: PhoneVocabulary? = null,
    val request: StoryRequest? = null,
    val reply: StoryReply? = null,
    val loaded: Boolean = false,
    val connectionError: Boolean = false,
    val expired: Boolean = false,
) {
    val pending: Boolean get() = request != null && reply == null && !expired
}

internal class StorySendFailure(message: String) : Exception(message)

/** The latest request and reply are DataItems. They survive a closed watch screen and app restart. */
internal class WatchStoryBridge(context: Context) {
    private val app = context.applicationContext
    private val data = Wearable.getDataClient(app)
    private val nodes = Wearable.getNodeClient(app)
    private val gate = Mutex()
    private val mutable = MutableStateFlow(WatchStorySnapshot())
    private val storyRoot = Uri.parse("wear://*${StoryWire.ROOT}/")
    private var unconfirmed: StoryRequest? = null
    val state = mutable.asStateFlow()

    suspend fun observeWhileVisible() {
        callbackFlow<Unit> {
            val listener = DataClient.OnDataChangedListener { trySend(Unit) }
            val registration = runCatching { data.addListener(listener, storyRoot, DataClient.FILTER_PREFIX) }.getOrNull()
            registration?.addOnCompleteListener { trySend(Unit) }
            trySend(Unit)
            // Handles expiry and recovers if listener registration or a delivery callback was missed.
            val poller = launch {
                while (true) {
                    delay(12_000)
                    trySend(Unit)
                }
            }
            awaitClose {
                poller.cancel()
                // A Tasks registration may complete after cancellation of this collection.
                registration?.addOnSuccessListener { data.removeListener(listener) }
            }
        }.buffer(Channel.CONFLATED).collect { refresh() }
    }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        gate.withLock {
            try {
                mutable.value = withTimeout(10_000) { readSnapshot() }
                if (mutable.value.request?.id == unconfirmed?.id) unconfirmed = null
            } catch (_: TimeoutCancellationException) {
                markConnectionError()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                markConnectionError()
            }
        }
    }

    suspend fun submit(topic: String) = withContext(Dispatchers.IO) {
        gate.withLock {
            val current = mutable.value
            val vocabulary = current.vocabulary ?: throw StorySendFailure("Сначала отправьте слова с телефона.")
            if (current.connectionError) throw StorySendFailure("Проверьте связь с телефоном и обновите экран.")
            if (current.pending) throw StorySendFailure("Предыдущий запрос ещё выполняется.")
            val cleanTopic = topic.trim()
            if (cleanTopic.isEmpty() || cleanTopic.length > StoryWire.MAX_TOPIC_CHARS) {
                throw StorySendFailure("Введите короткую тему рассказа.")
            }
            val now = System.currentTimeMillis()
            val request = unconfirmed?.takeIf {
                it.vocabularyId == vocabulary.value.id && it.targetPhoneNodeId == vocabulary.phoneNodeId &&
                    it.topic == cleanTopic && StoryWire.isFresh(it.createdAt, now)
            } ?: StoryRequest(UUID.randomUUID().toString(), vocabulary.value.id, vocabulary.phoneNodeId, cleanTopic, now)
            val payload = try {
                StoryWire.encodeRequest(request)
            } catch (_: IllegalArgumentException) {
                throw StorySendFailure("Не удалось прочитать тему или список слов. Отправьте слова с телефона ещё раз.")
            }
            unconfirmed = request
            try {
                val item = PutDataMapRequest.create(StoryWire.REQUEST_PATH).apply {
                    dataMap.putByteArray(StoryWire.PAYLOAD_KEY, payload)
                }.asPutDataRequest().setUrgent()
                withTimeout(12_000) { data.putDataItem(item).await() }
            } catch (_: TimeoutCancellationException) {
                throw StorySendFailure("Часы пока не подтвердили отправку. Обновите экран или повторите.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw StorySendFailure("Не удалось отправить тему. Проверьте связь с телефоном и повторите.")
            }
            mutable.value = current.copy(request = request, reply = null, expired = false)
            unconfirmed = null
        }
    }

    private fun markConnectionError() {
        val current = mutable.value
        val expired = current.request?.let { !StoryWire.isFresh(it.createdAt, System.currentTimeMillis()) } ?: false
        mutable.value = current.copy(loaded = true, connectionError = true, expired = expired)
    }

    private suspend fun readSnapshot(): WatchStorySnapshot {
        val localNodeId = nodes.localNode.await().id
        val resultPath = StoryWire.resultPath(localNodeId)
        val items = data.getDataItems(storyRoot, DataClient.FILTER_PREFIX).await()
        var vocabulary: PhoneVocabulary? = null
        var request: StoryRequest? = null
        val replies = mutableMapOf<String, StoryReply>()
        try {
            for (item in items) {
                val uri = item.uri
                val sender = uri.host ?: continue
                if (uri.scheme != "wear") continue
                when {
                    uri.path == StoryWire.VOCABULARY_PATH && sender != localNodeId -> {
                        val value = item.decode(StoryWire::decodeVocabulary) ?: continue
                        val old = vocabulary
                        if (old == null || value.updatedAt > old.value.updatedAt ||
                            (value.updatedAt == old.value.updatedAt && sender > old.phoneNodeId)
                        ) vocabulary = PhoneVocabulary(sender, value)
                    }
                    uri.path == StoryWire.REQUEST_PATH && sender == localNodeId -> {
                        request = item.decode(StoryWire::decodeRequest)
                    }
                    uri.path == resultPath && sender != localNodeId -> {
                        item.decode(StoryWire::decodeReply)?.let { replies[sender] = it }
                    }
                }
            }
        } finally {
            items.release()
        }
        val reply = request?.let { active -> replies[active.targetPhoneNodeId]?.takeIf { it.requestId == active.id } }
        val expired = request?.let { !StoryWire.isFresh(it.createdAt, System.currentTimeMillis()) } ?: false
        return WatchStorySnapshot(vocabulary, request, reply, loaded = true, expired = expired)
    }

    private fun <T> DataItem.decode(decode: (ByteArray) -> T): T? = runCatching {
        DataMapItem.fromDataItem(this).dataMap.getByteArray(StoryWire.PAYLOAD_KEY)?.let(decode)
    }.getOrNull()
}
