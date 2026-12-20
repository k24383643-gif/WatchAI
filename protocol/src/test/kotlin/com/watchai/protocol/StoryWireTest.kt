package com.watchai.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StoryWireTest {
    private val vocabularyId = "7613b140-35b3-41e0-8385-e723d8205bcc"
    private val requestId = "b31e640a-561a-4f5f-926c-47cf9b431cf1"
    private val now = 1_750_000_000_000L
    private val vocabulary = StoryVocabulary(vocabularyId, "curious\nlantern\nfind out", now)
    private val request = StoryRequest(requestId, vocabularyId, "phone-1", "Прогулка в лесу 🌲", now)

    @Test fun vocabularyAndDictatedTopicRoundTrip() {
        assertEquals(vocabulary, StoryWire.decodeVocabulary(StoryWire.encodeVocabulary(vocabulary)))
        assertEquals(request, StoryWire.decodeRequest(StoryWire.encodeRequest(request)))
    }

    @Test fun successAndErrorRoundTripWithTheSameRequestId() {
        val success = StoryReply(requestId, text = "They wanted to find out where the lantern came from.")
        val error = StoryReply(requestId, error = "Сохраните слова на телефоне ещё раз.")
        assertEquals(success, StoryWire.decodeReply(StoryWire.encodeReply(success)))
        assertEquals(error, StoryWire.decodeReply(StoryWire.encodeReply(error)))
    }

    @Test fun rejectsAmbiguousOrBlankReplies() {
        rejected { StoryWire.encodeReply(StoryReply(requestId)) }
        rejected { StoryWire.encodeReply(StoryReply(requestId, text = "done", error = "failed")) }
        rejected { StoryWire.encodeReply(StoryReply(requestId, text = "  \n ")) }
        rejected { StoryWire.decodeReply("""{"requestId":"$requestId","text":null,"error":null}""".toByteArray()) }
    }

    @Test fun pathsCannotBeRedirectedByAnUntrustedNodeId() {
        assertEquals("${StoryWire.RESULT_PREFIX}watch-2.a", StoryWire.resultPath("watch-2.a"))
        for (invalid in listOf("", ".", "..", "watch/2", "watch%2F2", "watch?2", "watch#2", "watch 2", "a".repeat(129))) {
            rejected { StoryWire.resultPath(invalid) }
            rejected { StoryWire.encodeRequest(request.copy(targetPhoneNodeId = invalid)) }
        }
    }

    @Test fun rejectsInvalidIdentityTimestampsAndText() {
        rejected { StoryWire.encodeRequest(request.copy(id = requestId.uppercase())) }
        rejected { StoryWire.encodeRequest(request.copy(vocabularyId = "short")) }
        rejected { StoryWire.encodeRequest(request.copy(createdAt = 0L)) }
        rejected { StoryWire.encodeRequest(request.copy(topic = "x".repeat(StoryWire.MAX_TOPIC_CHARS + 1))) }
        rejected { StoryWire.encodeVocabulary(vocabulary.copy(updatedAt = -1L)) }
        rejected { StoryWire.encodeVocabulary(vocabulary.copy(words = "hello\u0000world")) }
        rejected { StoryWire.encodeReply(StoryReply(requestId, text = "x".repeat(StoryWire.MAX_STORY_CHARS + 1))) }
        rejected { StoryWire.encodeReply(StoryReply(requestId, error = "x".repeat(StoryWire.MAX_ERROR_CHARS + 1))) }
    }

    @Test fun rejectsOversizedMalformedAndWronglyTypedPayloads() {
        rejected { StoryWire.decodeRequest(ByteArray(StoryWire.MAX_PAYLOAD_BYTES + 1)) }
        rejected { StoryWire.decodeRequest(byteArrayOf(0xc0.toByte(), 0x80.toByte())) }
        rejected { StoryWire.decodeRequest("{broken}".toByteArray()) }
        rejected { StoryWire.decodeRequest("[]".toByteArray()) }
        rejected { StoryWire.decodeVocabulary("""{"id":"$vocabularyId","words":"hello","updatedAt":"$now"}""".toByteArray()) }
        rejected { StoryWire.decodeReply("""{"requestId":"$requestId","text":5}""".toByteArray()) }
        rejected { StoryWire.decodeReply("""{"requestId":"$requestId","text":"ok","key":"unknown"}""".toByteArray()) }
        rejected { StoryWire.decodeReply("""{"requestId":"$requestId","text":"\ud800"}""".toByteArray()) }
    }

    @Test fun expiryHandlesBoundariesClockSkewAndExtremeValues() {
        assertTrue(StoryWire.isFresh(now, now))
        assertTrue(StoryWire.isFresh(now - StoryWire.REQUEST_TTL_MS, now))
        assertFalse(StoryWire.isFresh(now - StoryWire.REQUEST_TTL_MS - 1, now))
        assertTrue(StoryWire.isFresh(now + 60_000, now))
        assertFalse(StoryWire.isFresh(now + 60_001, now))
        assertFalse(StoryWire.isFresh(Long.MAX_VALUE, now))
        assertFalse(StoryWire.isFresh(Long.MIN_VALUE, now))
        assertFalse(StoryWire.isFresh(now, Long.MIN_VALUE))
    }

    private fun rejected(block: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { block() }
    }
}
