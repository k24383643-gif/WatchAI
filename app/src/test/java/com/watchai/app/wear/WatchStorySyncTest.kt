package com.watchai.app.wear

import android.app.Application
import android.net.Uri
import com.watchai.protocol.StoryWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WatchStorySyncTest {
    private val requestPath = StoryWire.REQUEST_PATH
    private val source = Uri.parse("wear://watch123$requestPath")
    private val requestId = "228c80e7-cb88-4eb7-a4ad-cd1b34c0cad3"

    @Test fun onlyExactRequestPathAndPlainOriginCanScheduleWork() {
        assertTrue(WatchStorySync.validSource(source))
        listOf(
            "https://watch123$requestPath",
            "wear://*$requestPath",
            "wear://watch123:456$requestPath",
            "wear://user@watch123$requestPath",
            "wear://watch%31%32%33$requestPath",
            "wear://watch123$requestPath/extra",
            "wear://watch123$requestPath?param=extra",
            "wear://watch123$requestPath#extra",
            "wear://watch123${requestPath.replace("story", "%73tory")}",
            "wear://watch123${StoryWire.VOCABULARY_PATH}",
        ).forEach { assertFalse(it, WatchStorySync.validSource(Uri.parse(it))) }
    }

    @Test fun repeatedEventsReuseWorkAndSeparateWatchOriginsDoNotCollide() {
        val first = WatchStorySync.identity(source, requestId)
        assertEquals(first, WatchStorySync.identity(Uri.parse(source.toString()), requestId))
        assertNotEquals(first, WatchStorySync.identity(Uri.parse("wear://watch456$requestPath"), requestId))
        assertNotEquals(first, WatchStorySync.identity(source, "ab0b9706-8938-48d4-8e55-55936fcb16ab"))
    }
}
