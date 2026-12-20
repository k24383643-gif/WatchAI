package com.watchai.wear.storage

import android.app.Application
import android.graphics.Bitmap
import com.watchai.protocol.BatchManifest
import com.watchai.protocol.CardManifest
import com.watchai.protocol.WireCodec
import com.watchai.wear.transfer.ReceiveEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlinx.coroutines.test.runTest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WatchStoreTest {
    private lateinit var store: WatchStore
    private lateinit var bytes: ByteArray
    private lateinit var manifest: BatchManifest
    @Before fun prepare() {
        RuntimeEnvironment.getApplication().filesDir.resolve("watch_cards").deleteRecursively()
        WatchStore.resetForTests()
        store = WatchStore.get(RuntimeEnvironment.getApplication())
        val image = Bitmap.createBitmap(1080, 1080, Bitmap.Config.ARGB_8888)
        val stream = ByteArrayOutputStream()
        image.compress(Bitmap.CompressFormat.PNG, 100, stream); image.recycle()
        bytes = stream.toByteArray()
        manifest = BatchManifest(batchId="test-batch",createdAt=1,sourceTitle="Задача",cards=listOf(CardManifest(1,"Теорема","32",1,"c1",WireCodec.digest(bytes),bytes.size.toLong())))
    }
    @After fun reset() { WatchStore.resetForTests() }
    @Test fun fullCommitSurvivesRestartAndDoesNotDuplicate() {
        store.writeCard(manifest, 1, ByteArrayInputStream(bytes))
        assertTrue(store.commit(manifest, WireCodec.digest(WireCodec.encodeBatch(manifest))))
        assertFalse(store.commit(manifest, WireCodec.digest(WireCodec.encodeBatch(manifest))))
        WatchStore.resetForTests()
        val restored = WatchStore.get(RuntimeEnvironment.getApplication())
        assertEquals(1, restored.state.value.batches.size)
        assertTrue(restored.verifiedFile(manifest, 1))
    }
    @Test fun partialBatchIsInvisibleAndResumable() {
        val multi = manifest.copy(cards=manifest.cards + manifest.cards.first().copy(index=2,assetKey="c2"))
        store.writeCard(multi,1,ByteArrayInputStream(bytes))
        try { store.commit(multi,WireCodec.digest(WireCodec.encodeBatch(multi))); fail() } catch (_: IllegalArgumentException) { }
        assertTrue(store.state.value.batches.isEmpty())
        WatchStore.resetForTests(); store=WatchStore.get(RuntimeEnvironment.getApplication())
        assertTrue(store.verifiedFile(multi,1))
        store.writeCard(multi,2,ByteArrayInputStream(bytes))
        assertTrue(store.commit(multi,WireCodec.digest(WireCodec.encodeBatch(multi))))
    }
    @Test fun corruptionIsRejectedBeforePublication() {
        try { store.writeCard(manifest,1,ByteArrayInputStream(bytes.copyOf(bytes.size-1))); fail() } catch (_: IllegalArgumentException) { }
        assertFalse(store.file(manifest.batchId,1).exists())
        assertTrue(store.state.value.batches.isEmpty())
    }
    @Test fun wrongDimensionsAreRejectedEvenWithCorrectHash() {
        val image=Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888)
        val stream=ByteArrayOutputStream(); image.compress(Bitmap.CompressFormat.PNG,100,stream); image.recycle()
        val data=stream.toByteArray(); val invalid=manifest.copy(cards=listOf(manifest.cards.first().copy(sha256=WireCodec.digest(data),byteCount=data.size.toLong())))
        try { store.writeCard(invalid,1,ByteArrayInputStream(data)); fail() } catch (_: IllegalArgumentException) { }
        assertFalse(store.file(manifest.batchId,1).exists())
    }
    @Test fun durableEventJournalPreservesDeletionAndNewerEvent() {
        val uri="wear://phone/watchai/v1/batch/test-batch"
        store.recordEvent(uri,false); val first=store.state.value.events.first()
        store.recordEvent(uri,true); store.finishEvent(first)
        WatchStore.resetForTests(); store=WatchStore.get(RuntimeEnvironment.getApplication())
        assertTrue(store.state.value.events.single().deleted)
    }
    @Test fun clearingIsDurableAndSuppressesImmediateRedelivery() {
        store.writeCard(manifest,1,ByteArrayInputStream(bytes)); store.commit(manifest,WireCodec.digest(WireCodec.encodeBatch(manifest)))
        store.clearLocal(); WatchStore.resetForTests(); store=WatchStore.get(RuntimeEnvironment.getApplication())
        assertTrue(store.state.value.batches.isEmpty()); assertTrue(store.isSuppressed(manifest.batchId)); assertFalse(store.file(manifest.batchId,1).exists())
        store.allowAgain(); assertFalse(store.isSuppressed(manifest.batchId))
    }
    @Test fun phoneDeletionRemovesCommittedLocalBatch() {
        store.writeCard(manifest,1,ByteArrayInputStream(bytes)); store.commit(manifest,WireCodec.digest(WireCodec.encodeBatch(manifest)))
        store.deleteBatch(manifest.batchId)
        WatchStore.resetForTests(); store=WatchStore.get(RuntimeEnvironment.getApplication())
        assertTrue(store.state.value.batches.isEmpty()); assertFalse(store.file(manifest.batchId,1).exists())
    }
    @Test fun acknowledgementSeesEveryImageAndPersistedMetadata() = runTest {
        val multi=manifest.copy(cards=manifest.cards + manifest.cards.first().copy(index=2,assetKey="c2"))
        var ackCount=0
        val engine=ReceiveEngine(store)
        val newly=engine.receive(multi.batchId,WireCodec.encodeBatch(multi),openAsset={ ByteArrayInputStream(bytes) },acknowledge={ saved ->
            ackCount++
            assertEquals(2,saved.manifest.cards.size)
            assertTrue(multi.cards.all { store.verifiedFile(multi,it.index) })
            WatchStore.resetForTests()
            assertEquals(saved,WatchStore.get(RuntimeEnvironment.getApplication()).existing(multi.batchId))
        })
        assertTrue(newly); assertEquals(1,ackCount)
    }
    @Test fun missingAssetNeverAcknowledgesAndResumeFetchesOnlyMissingFile() = runTest {
        val multi=manifest.copy(cards=manifest.cards + manifest.cards.first().copy(index=2,assetKey="c2"))
        var ackCount=0
        try {
            ReceiveEngine(store).receive(multi.batchId,WireCodec.encodeBatch(multi),openAsset={ card ->
                if(card.index==2) throw java.io.IOException("connection interrupted")
                ByteArrayInputStream(bytes)
            },acknowledge={ ackCount++ })
            fail()
        } catch (_: java.io.IOException) { }
        assertEquals(0,ackCount); assertNull(store.existing(multi.batchId))
        WatchStore.resetForTests(); store=WatchStore.get(RuntimeEnvironment.getApplication())
        val fetched=mutableListOf<Int>()
        ReceiveEngine(store).receive(multi.batchId,WireCodec.encodeBatch(multi),openAsset={ card -> fetched += card.index; ByteArrayInputStream(bytes) },acknowledge={ ackCount++ })
        assertEquals(listOf(2),fetched); assertEquals(1,ackCount)
    }
    @Test fun corruptedAssetNeverAcknowledges() = runTest {
        var ackCount=0
        try {
            ReceiveEngine(store).receive(manifest.batchId,WireCodec.encodeBatch(manifest),openAsset={ ByteArrayInputStream(bytes.copyOf(bytes.size-1)) },acknowledge={ ackCount++ })
            fail()
        } catch (_: IllegalArgumentException) { }
        assertEquals(0,ackCount); assertTrue(store.state.value.batches.isEmpty())
    }
    @Test fun acknowledgementFailureCanRetryWithoutRedownloadingOrDuplicating() = runTest {
        val data=WireCodec.encodeBatch(manifest)
        try {
            ReceiveEngine(store).receive(manifest.batchId,data,openAsset={ ByteArrayInputStream(bytes) },acknowledge={ throw java.io.IOException("ack interrupted") })
            fail()
        } catch (_: java.io.IOException) { }
        assertNotNull(store.existing(manifest.batchId))
        WatchStore.resetForTests(); store=WatchStore.get(RuntimeEnvironment.getApplication())
        var ackCount=0
        val newCommit=ReceiveEngine(store).receive(manifest.batchId,data,openAsset={ error("Already verified asset was requested again") },acknowledge={ ackCount++ })
        assertFalse(newCommit); assertEquals(1,ackCount); assertEquals(1,store.state.value.batches.size)
    }
    @Test fun mismatchedPathCannotWriteFilesOrAcknowledge() = runTest {
        var ackCount=0
        try {
            ReceiveEngine(store).receive("wrong-batch",WireCodec.encodeBatch(manifest),openAsset={ error("Must validate before reading assets") },acknowledge={ ackCount++ })
            fail()
        } catch (_: IllegalArgumentException) { }
        assertEquals(0,ackCount); assertTrue(store.state.value.batches.isEmpty())
    }
    @Test fun startupFinishesLocalClearInterruptedAfterIndexCommit() {
        store.writeCard(manifest,1,ByteArrayInputStream(bytes)); store.commit(manifest,WireCodec.digest(WireCodec.encodeBatch(manifest)))
        store.clearLocal()
        // Simulate a process kill after committing the suppression but before the OS unlinks PNGs.
        val orphan=store.file(manifest.batchId,1); orphan.parentFile!!.mkdirs(); orphan.writeBytes(bytes)
        assertTrue(orphan.exists())
        WatchStore.resetForTests(); store=WatchStore.get(RuntimeEnvironment.getApplication())
        assertFalse(orphan.exists()); assertTrue(store.isSuppressed(manifest.batchId)); assertTrue(store.state.value.batches.isEmpty())
    }
    @Test fun localClearWinsOverAssetReadInProgress() {
        store.writeCard(manifest,1,ByteArrayInputStream(bytes)); store.commit(manifest,WireCodec.digest(WireCodec.encodeBatch(manifest)))
        val racingInput=object: ByteArrayInputStream(bytes) {
            private var cleared=false
            override fun read(buffer:ByteArray,offset:Int,length:Int):Int {
                if(!cleared) { cleared=true; store.clearLocal() }
                return super.read(buffer,offset,length)
            }
        }
        try { store.writeCard(manifest,1,racingInput); fail() } catch (_: IllegalArgumentException) { }
        assertFalse(store.file(manifest.batchId,1).exists()); assertTrue(store.state.value.batches.isEmpty())
    }
    @Test fun atomicDiskReplacesExistingFileAndUncommittedWriteKeepsOldValue() {
        val file=RuntimeEnvironment.getApplication().filesDir.resolve("atomic-replace-test.json")
        val atomic=AtomicDiskFile(file)
        atomic.startWrite().let { stream -> stream.write("first".toByteArray()); atomic.finishWrite(stream) }
        atomic.startWrite().let { stream -> stream.write("second".toByteArray()); atomic.finishWrite(stream) }
        assertEquals("second",atomic.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        atomic.startWrite().let { stream -> stream.write("interrupted".toByteArray()); stream.close() }
        assertEquals("second",AtomicDiskFile(file).openRead().use { it.readBytes().toString(Charsets.UTF_8) })
    }
    @Test fun unchangedRecoveryAcknowledgesWithoutRewritingTheIndex() = runTest {
        val engine=ReceiveEngine(store)
        val data=WireCodec.encodeBatch(manifest)
        engine.receive(manifest.batchId,data,openAsset={ ByteArrayInputStream(bytes) },acknowledge={ })
        val saved=store.existing(manifest.batchId)
        val index=RuntimeEnvironment.getApplication().filesDir.resolve("watch_cards/index.json")
        assertTrue(index.setLastModified(1234000L))
        val originalModified=index.lastModified()
        var acknowledged=0
        val newCommit=engine.receive(manifest.batchId,data,openAsset={ error("Committed images must not be downloaded again") },acknowledge={
            assertEquals(saved,it); acknowledged++
        })
        assertFalse(newCommit); assertEquals(1,acknowledged)
        assertEquals(originalModified,index.lastModified())
    }
    @Test fun committedFileCorruptionIsRepairedBeforeAcknowledgingRecovery() = runTest {
        val engine=ReceiveEngine(store)
        val data=WireCodec.encodeBatch(manifest)
        engine.receive(manifest.batchId,data,openAsset={ ByteArrayInputStream(bytes) },acknowledge={ })
        val saved=store.existing(manifest.batchId)
        val corrupt=bytes.clone(); corrupt[corrupt.lastIndex]=(corrupt.last().toInt() xor 1).toByte()
        store.file(manifest.batchId,1).writeBytes(corrupt)
        var fetched=0
        var acknowledgements=0
        engine.receive(manifest.batchId,data,openAsset={ fetched++; ByteArrayInputStream(bytes) },acknowledge={
            assertTrue(store.verifiedFile(manifest,1)); assertEquals(saved,it); acknowledgements++
        })
        assertEquals(1,fetched); assertEquals(1,acknowledgements); assertEquals(1,store.state.value.batches.size)
    }
}
