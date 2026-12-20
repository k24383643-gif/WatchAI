package com.watchai.wear.story

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit end-to-end synthetic test. Default instrumentation never triggers a Gemini request. */
@RunWith(AndroidJUnit4::class)
class WatchStoryLiveTest {
    @Test fun watchTopicReceivesARealStoryThroughThePhone() = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(
            "Requires explicit watchai_story_live=true",
            InstrumentationRegistry.getArguments().getString("watchai_story_live") == "true",
        )
        val context = instrumentation.targetContext
        val bridge = WatchStoryBridge(context)
        bridge.refresh()
        val initial = bridge.state.value
        val vocabulary = initial.vocabulary
        val expectedWords = listOf("curious", "lantern", "find out")
        val actualWords = vocabulary?.value?.words?.split(',', ';', '\n', '\r')
            ?.map { it.trim().lowercase(Locale.ROOT) }?.filter { it.isNotEmpty() }
        assumeTrue("Only the explicitly prepared synthetic vocabulary may be used", actualWords == expectedWords)
        assumeTrue("Do not replace a pending user request", !initial.pending)
        assertTrue("The local Data Layer could not be read", initial.loaded)
        assertFalse("The local Data Layer is unavailable", initial.connectionError)

        val topic = "An adventure in a forest at dusk"
        bridge.submit(topic)
        val submitted = requireNotNull(bridge.state.value.request)
        assertEquals(topic, submitted.topic)
        assertEquals(requireNotNull(vocabulary).value.id, submitted.vocabularyId)

        val reply = withTimeout(120_000) {
            var received = bridge.state.value.reply
            while (received?.requestId != submitted.id) {
                bridge.refresh()
                val snapshot = bridge.state.value
                assertEquals("The latest watch request changed during the audit", submitted.id, snapshot.request?.id)
                received = snapshot.reply
                if (received?.requestId != submitted.id) delay(1_000)
            }
            requireNotNull(received)
        }
        assertNull("The phone returned a generation error", reply.error)
        assertNotNull("The watch received no story text", reply.text)
        val story = requireNotNull(reply.text)
        expectedWords.forEach { word ->
            val pattern = word.split(' ').joinToString("\\s+") { Regex.escape(it) }
            assertTrue("A required synthetic term is absent", Regex("\\b$pattern\\b", RegexOption.IGNORE_CASE).containsMatchIn(story))
        }
        assertTrue("The received story is empty", story.isNotBlank())
        val export = buildJsonObject {
            put("request_id", submitted.id)
            put("vocabulary_id", submitted.vocabularyId)
            put("topic", topic)
            put("story", story)
            put("words", buildJsonArray { expectedWords.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        }
        File(context.cacheDir, "watch-story-live.json").writeText(export.toString(), Charsets.UTF_8)
        instrumentation.sendStatus(0, Bundle().apply {
            putString("watchai_story_live", "received=true required_terms=${expectedWords.size} characters=${story.length}")
        })
    }
}
