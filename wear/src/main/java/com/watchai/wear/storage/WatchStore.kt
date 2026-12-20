package com.watchai.wear.storage

import android.content.Context
import android.graphics.BitmapFactory
import com.watchai.protocol.BatchManifest
import com.watchai.protocol.TransferProtocol
import com.watchai.protocol.WireCodec
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable data class StoredBatch(val manifest: BatchManifest, val manifestSha256: String, val receivedAt: Long)
@Serializable data class InboxEvent(val uri: String, val deleted: Boolean, val token: Long)
@Serializable data class WatchSnapshot(
    val batches: List<StoredBatch> = emptyList(),
    val suppressed: Set<String> = emptySet(),
    val events: List<InboxEvent> = emptyList(),
    val status: String = "Ожидание карточек с телефона",
)

/** Metadata is published only after every PNG is verified and atomically committed. */
class WatchStore private constructor(context: Context) {
    private val root = File(context.filesDir, "watch_cards").apply { mkdirs() }
    private val metadata = AtomicDiskFile(File(root, "index.json"))
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
    private val mutable = MutableStateFlow(read())
    val state: StateFlow<WatchSnapshot> = mutable

    init { cleanupSuppressed() }

    /** A persisted suppression is also a delete intent if the process died during local clear. */
    private fun cleanupSuppressed() {
        mutable.value.suppressed.filter { Regex("[A-Za-z0-9_-]{1,100}").matches(it) }.forEach { id ->
            try { File(root, id).deleteRecursively() } catch (_: Exception) { }
        }
    }

    private fun read(): WatchSnapshot = try {
        if (metadata.baseFile.exists()) {
            json.decodeFromString<WatchSnapshot>(metadata.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        } else WatchSnapshot()
    } catch (_: Exception) { WatchSnapshot(status = "Не удалось прочитать индекс. Повторите синхронизацию.") }

    @Synchronized private fun update(value: WatchSnapshot) {
        val stream = metadata.startWrite()
        try {
            stream.write(json.encodeToString(value).toByteArray(Charsets.UTF_8))
            metadata.finishWrite(stream)
            mutable.value = value
        } catch (error: Exception) { metadata.failWrite(stream); throw error }
    }
    @Synchronized fun recordEvent(uri: String, deleted: Boolean) {
        val previous = mutable.value
        val token = maxOf(System.currentTimeMillis(), (previous.events.maxOfOrNull { it.token } ?: 0) + 1)
        update(previous.copy(events = previous.events.filterNot { it.uri == uri } + InboxEvent(uri, deleted, token)))
    }
    @Synchronized fun finishEvent(event: InboxEvent) {
        update(mutable.value.copy(events = mutable.value.events.filterNot { it.uri == event.uri && it.token == event.token }))
    }
    @Synchronized fun status(text: String) {
        val next = text.take(180)
        if (mutable.value.status != next) update(mutable.value.copy(status = next))
    }
    @Synchronized fun isSuppressed(id: String) = id in mutable.value.suppressed
    @Synchronized fun existing(id: String) = mutable.value.batches.firstOrNull { it.manifest.batchId == id }
    fun file(batchId: String, index: Int): File {
        require(Regex("[A-Za-z0-9_-]{1,100}").matches(batchId) && index in 1..TransferProtocol.MAX_CARDS)
        return File(File(root, batchId), "${index.toString().padStart(3, '0')}.png")
    }
    fun verifiedFile(batch: BatchManifest, index: Int, validatePng: Boolean = true): Boolean {
        val card = batch.cards.first { it.index == index }
        val file = file(batch.batchId, index)
        return file.isFile && file.length() == card.byteCount && try {
            val data = file.readBytes()
            WireCodec.digest(data) == card.sha256 && (!validatePng || validPng(data))
        } catch (_: Exception) { false }
    }
    fun writeCard(batch: BatchManifest, index: Int, source: InputStream) {
        val card = batch.cards.first { it.index == index }
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var count = 0L
        while (true) {
            val read = source.read(chunk)
            if (read < 0) break
            count += read
            require(count <= card.byteCount && count <= TransferProtocol.MAX_CARD_BYTES) { "Карточка превышает допустимый размер" }
            buffer.write(chunk, 0, read)
        }
        val bytes = buffer.toByteArray()
        require(count == card.byteCount && WireCodec.digest(bytes) == card.sha256) { "Ошибка проверки целостности карточки" }
        require(validPng(bytes)) { "Ожидалось PNG 1080 × 1080" }
        synchronized(this) {
            // A local clear can happen while an Asset is still being read. Its persisted intent
            // must win over that in-flight download, without holding this lock during Bluetooth IO.
            require(!isSuppressed(batch.batchId)) { "Комплект удалён пользователем" }
            val destination = file(batch.batchId, index)
            destination.parentFile!!.mkdirs()
            val atomic = AtomicDiskFile(destination)
            val stream = atomic.startWrite()
            try { stream.write(bytes); atomic.finishWrite(stream) }
            catch (error: Exception) { atomic.failWrite(stream); throw error }
        }
    }
    @Synchronized fun commit(batch: BatchManifest, manifestHash: String): Boolean {
        WireCodec.validate(batch)
        require(Regex("[0-9a-f]{64}").matches(manifestHash))
        require(batch.cards.all { verifiedFile(batch, it.index) }) { "Комплект ещё не получен полностью" }
        val prior = existing(batch.batchId)
        require(prior == null || prior.manifestSha256 == manifestHash) { "Содержимое комплекта изменилось" }
        if (isSuppressed(batch.batchId)) return false
        if (prior != null) return false
        val saved = StoredBatch(batch, manifestHash, System.currentTimeMillis())
        update(mutable.value.copy(batches = (mutable.value.batches + saved).sortedByDescending { it.manifest.createdAt }, status = "Получено ${batch.cards.size} карточек"))
        return true
    }
    @Synchronized fun deleteBatch(id: String, suppress: Boolean = false) {
        require(Regex("[A-Za-z0-9_-]{1,100}").matches(id))
        val old = mutable.value
        // Commit the intent before touching files; recovery can remove any orphan files later.
        update(old.copy(batches = old.batches.filterNot { it.manifest.batchId == id }, suppressed = if (suppress) old.suppressed + id else old.suppressed - id))
        val directory = File(root, id)
        if (directory.exists() && !directory.deleteRecursively()) {
            throw java.io.IOException("Не удалось полностью удалить локальный комплект")
        }
    }
    @Synchronized fun clearLocal() {
        val old = mutable.value
        val ids = old.batches.map { it.manifest.batchId }
        update(old.copy(batches = emptyList(), suppressed = old.suppressed + ids, status = "Локальные карточки удалены"))
        ids.forEach { File(root, it).deleteRecursively() }
    }
    @Synchronized fun allowAgain() { update(mutable.value.copy(suppressed = emptySet(), status = "Запрошено повторное получение")) }

    private fun validPng(bytes: ByteArray): Boolean {
        val signature = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        if (bytes.size < 24 || !bytes.copyOfRange(0, 8).contentEquals(signature)) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth != 1080 || bounds.outHeight != 1080 || bounds.outMimeType != "image/png") return false
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        return (bitmap.width == 1080 && bitmap.height == 1080).also { bitmap.recycle() }
    }
    companion object {
        @Volatile private var instance: WatchStore? = null
        fun get(context: Context): WatchStore = instance ?: synchronized(this) {
            instance ?: WatchStore(context.applicationContext).also { instance = it }
        }
        internal fun resetForTests() { instance = null }
    }
}
