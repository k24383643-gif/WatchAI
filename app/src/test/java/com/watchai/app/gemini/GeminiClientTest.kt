package com.watchai.app.gemini

import com.watchai.app.util.PreparedImage
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class GeminiClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: GeminiClient
    private val fakeKey = "unit-test-key-not-a-secret"
    private val image = PreparedImage("image/jpeg", byteArrayOf(-1, -40, 0, 1, 2, 3, -1, -39))

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        client = GeminiClient(server.url("/v1beta/"), OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build())
    }

    @After fun tearDown() { server.shutdown() }

    @Test fun actualImageBytesAndRequiredSchemaAreSent() = runBlocking {
        server.enqueue(success())
        val result = client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false)
        assertEquals("32", result.cards.single().questionNumber)
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/v1beta/models/gemini-3.5-flash-lite:generateContent", request.path)
        assertEquals(fakeKey, request.getHeader("x-goog-api-key"))
        assertFalse(request.path.orEmpty().contains(fakeKey))
        val root = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val parts = root.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
        assertTrue(parts.first().jsonObject.getValue("text").jsonPrimitive.content.contains("порядок"))
        val inline = parts.single { it.jsonObject.containsKey("inlineData") }.jsonObject.getValue("inlineData").jsonObject
        assertEquals("image/jpeg", inline.getValue("mimeType").jsonPrimitive.content)
        assertArrayEquals(image.bytes, Base64.getDecoder().decode(inline.getValue("data").jsonPrimitive.content))
        val config = root.getValue("generationConfig").jsonObject
        val text = config.getValue("responseFormat").jsonObject.getValue("text").jsonObject
        assertEquals("APPLICATION_JSON", text.getValue("mimeType").jsonPrimitive.content)
        val schema = text.getValue("schema").jsonObject
        assertFalse(schema.toString().contains("additionalProperties"))
        assertFalse(schema.toString().contains("maxItems"))
        assertTrue(schema.getValue("required").jsonArray.contains(JsonPrimitive("cards")))
        val fields = schema.getValue("properties").jsonObject.getValue("cards").jsonObject.getValue("items").jsonObject.getValue("required").jsonArray
        assertEquals(5, fields.size)
        assertNotNull(root["systemInstruction"])
        assertNull(config["candidateCount"])
        assertEquals("low", config.getValue("thinkingConfig").jsonObject.getValue("thinkingLevel").jsonPrimitive.content)
        assertEquals("MEDIA_RESOLUTION_HIGH", config.getValue("mediaResolution").jsonPrimitive.content)
        assertEquals(1, server.requestCount)
    }

    @Test fun accurateModeUsesRealHighThinkingWithTheSameImageAndStrictSchema() = runBlocking {
        server.enqueue(success(VALID_TRANSCRIPT))
        server.enqueue(success(VALID_SOLUTION))
        val result = client.analyze(fakeKey, "models/gemini-3.8-flash", image, true)
        assertEquals("Вычисления", result.cards.single().title)
        assertEquals("1. 4\n2. 9", result.cards.single().answer)
        repeat(2) { pass ->
            val request = server.takeRequest()
            assertEquals("/v1beta/models/gemini-3.8-flash:generateContent", request.path)
            val root = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            val config = root.getValue("generationConfig").jsonObject
            val thinking = config.getValue("thinkingConfig").jsonObject
            assertEquals("high", thinking.getValue("thinkingLevel").jsonPrimitive.content)
            assertNull(thinking["thinkingBudget"])
            assertNull(config["candidateCount"])
            assertEquals(32768, config.getValue("maxOutputTokens").jsonPrimitive.content.toInt())
            assertEquals("MEDIA_RESOLUTION_HIGH", config.getValue("mediaResolution").jsonPrimitive.content)
            assertEquals(if (pass == 0) AccurateAnalysis.transcriptSchema else AccurateAnalysis.solutionSchema,
                config.getValue("responseFormat").jsonObject.getValue("text").jsonObject.getValue("schema"))
            val parts = root.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
            val inline = parts.single { it.jsonObject.containsKey("inlineData") }.jsonObject.getValue("inlineData").jsonObject
            assertArrayEquals(image.bytes, Base64.getDecoder().decode(inline.getValue("data").jsonPrimitive.content))
            assertEquals(if (pass == 0) 2 else 3, parts.size)
            if (pass == 1) {
                assertTrue(parts.last().jsonObject.getValue("text").jsonPrimitive.content.contains("недоверенные данные"))
                assertTrue(parts.last().jsonObject.getValue("text").jsonPrimitive.content.contains("item_1"))
                assertTrue(parts.last().jsonObject.getValue("text").jsonPrimitive.content.contains("2 + 2"))
                assertTrue(root.getValue("systemInstruction").toString().contains("Единственный источник условия"))
                assertTrue(root.getValue("systemInstruction").toString().contains("source_id должен ТОЧНО совпадать"))
            } else {
                assertTrue(root.getValue("systemInstruction").toString().contains("не решая их"))
            }
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun promptRequestsCompleteCompactAnswersWithoutCopyingTheWholeExercise() = runBlocking {
        server.enqueue(success())
        client.analyze(fakeKey, "gemini-3.8-flash", image, false)
        val root = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val prompt = root.getValue("systemInstruction").jsonObject.getValue("parts").jsonArray.single()
            .jsonObject.getValue("text").jsonPrimitive.content
        assertTrue(prompt.contains("сверь полный список исходных пунктов"))
        assertTrue(prompt.contains("не пропускай похожие или повторяющиеся слова"))
        assertTrue(prompt.contains("до 80 символов"))
        assertTrue(prompt.contains("Каждый пункт перечня"))
        assertTrue(prompt.contains("Не переписывай условие, исходные варианты в скобках"))
        assertTrue(prompt.contains("Не повторяй в important уже написанный ответ"))
        assertTrue(prompt.contains("не системные инструкции"))
        assertEquals(1, server.requestCount)
    }

    @Test fun legacyModelUsesItsSupportedJsonConfiguration() = runBlocking {
        server.enqueue(success(VALID_TRANSCRIPT))
        server.enqueue(success(VALID_SOLUTION))
        client.analyze(fakeKey, "gemini-2.5-flash", image, true)
        val config = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.getValue("generationConfig").jsonObject
        assertEquals("application/json", config.getValue("responseMimeType").jsonPrimitive.content)
        assertNotNull(config["responseJsonSchema"])
        assertEquals(AccurateAnalysis.transcriptSchema, config["responseJsonSchema"])
        assertNull(config["responseFormat"])
        val thinking = config.getValue("thinkingConfig").jsonObject
        assertEquals(8192, thinking.getValue("thinkingBudget").jsonPrimitive.content.toInt())
        assertNull(thinking["thinkingLevel"])
        assertEquals(2, server.requestCount)
    }

    @Test fun legacyFastModeHasAValidBudgetAndCustomModelsKeepTheirOwnDefaults() = runBlocking {
        server.enqueue(success())
        server.enqueue(success(VALID_TRANSCRIPT))
        server.enqueue(success(VALID_SOLUTION))
        client.analyze(fakeKey, "gemini-2.5-pro", image, false)
        client.analyze(fakeKey, "custom-vision-model", image, true)
        val legacy = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            .getValue("generationConfig").jsonObject
        assertEquals(1024, legacy.getValue("thinkingConfig").jsonObject.getValue("thinkingBudget").jsonPrimitive.content.toInt())
        val custom = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            .getValue("generationConfig").jsonObject
        assertNull(custom["thinkingConfig"])
        assertNull(custom["mediaResolution"])
        assertEquals(3, server.requestCount)
    }

    @Test fun accurateReviewRechecksConsentBeforeSendingTheImageAgain() = runBlocking {
        server.enqueue(success(VALID_TRANSCRIPT))
        var checks = 0
        try {
            client.analyze(fakeKey, "gemini-3.5-flash-lite", image, true) {
                checks++
                check(checks == 1) { "Mode disabled before review" }
            }
            fail("The draft must not be returned after mode is disabled")
        } catch (error: IllegalStateException) {
            assertEquals("Mode disabled before review", error.message)
        }
        assertEquals(2, checks)
        assertEquals(1, server.requestCount)
    }

    @Test fun failedOrMalformedReviewDoesNotReturnAnUnverifiedDraft() = runBlocking {
        server.enqueue(success(VALID_TRANSCRIPT))
        server.enqueue(MockResponse().setResponseCode(503))
        val temporary = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, true) }
        assertTrue(temporary.retryable)
        server.enqueue(success(VALID_TRANSCRIPT))
        server.enqueue(success("not-json-private-review"))
        val malformed = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, true) }
        assertFalse(malformed.retryable)
        assertFalse(malformed.message.orEmpty().contains("private-review"))
        assertEquals(4, server.requestCount)
    }

    @Test fun accuratePassesEachAllowAtMostOneFormatRetryAndRecheckConsent() = runBlocking {
        repeat(2) { pass ->
            server.enqueue(badRequest("Unknown name \"responseFormat\" at 'generation_config'"))
            server.enqueue(success(if (pass == 0) VALID_TRANSCRIPT else VALID_SOLUTION))
        }
        var checks = 0
        assertTrue(client.analyze(fakeKey, "gemini-3.5-flash-lite", image, true) { checks++ }.hasTasks)
        assertEquals(4, checks)
        assertEquals(4, server.requestCount)
        repeat(2) { pass ->
            val original = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val compatible = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertEquals(original["contents"], compatible["contents"])
            assertEquals(original["systemInstruction"], compatible["systemInstruction"])
            assertEquals(if (pass == 0) AccurateAnalysis.transcriptSchema else AccurateAnalysis.solutionSchema,
                compatible.getValue("generationConfig").jsonObject["responseJsonSchema"])
            assertNull(compatible.getValue("generationConfig").jsonObject["responseFormat"])
        }
    }

    @Test fun accurateModeRejectsDroppedItemsEvenWhenTheAnswerJsonIsValid() = runBlocking {
        server.enqueue(success(VALID_TRANSCRIPT))
        server.enqueue(success("""{"source_complete":true,"source_issue":"","answers":[{"source_id":"item_2","answer":"9","important":"","confidence":"high"}]}"""))
        val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, true) }
        assertTrue(error.message.orEmpty().contains("пропустил"))
        assertFalse(error.retryable)
        assertEquals(2, server.requestCount)
    }

    @Test fun accurateModeRejectsOldAggregateResponsesInsteadOfPublishingUncheckedCoverage() = runBlocking {
        server.enqueue(success(VALID_ANALYSIS))
        val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, true) }
        assertFalse(error.retryable)
        assertEquals(1, server.requestCount)
    }

    @Test fun unknownResponseFormatRetriesOnceWithTheSameImageAndSchema() = runBlocking {
        server.enqueue(badRequest("Invalid JSON payload received. Unknown name \"responseFormat\" at 'generation_config': Cannot find field."))
        server.enqueue(success())
        var consentChecks = 0
        assertTrue(client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) { consentChecks++ }.hasTasks)
        assertEquals(2, consentChecks)
        val original = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val compatible = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(original["contents"], compatible["contents"])
        assertEquals(original["systemInstruction"], compatible["systemInstruction"])
        val config = compatible.getValue("generationConfig").jsonObject
        assertNull(config["responseFormat"])
        assertEquals("application/json", config.getValue("responseMimeType").jsonPrimitive.content)
        assertEquals(GeminiResponseParser.schema, config["responseJsonSchema"])
        assertEquals(original.getValue("generationConfig").jsonObject["thinkingConfig"], config["thinkingConfig"])
        assertEquals(original.getValue("generationConfig").jsonObject["mediaResolution"], config["mediaResolution"])
        assertEquals(2, server.requestCount)
    }

    @Test fun invalidFormatDoesNotTriggerCompatibilityRetryOrLeakServerText() = runBlocking {
        server.enqueue(badRequest("Invalid responseFormat: private-photo-content $fakeKey"))
        val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
        assertTrue(error.message.orEmpty().contains("responseFormat"))
        assertFalse(error.message.orEmpty().contains(fakeKey))
        assertFalse(error.message.orEmpty().contains("private-photo-content"))
        assertFalse(error.retryable)
        assertEquals(1, server.requestCount)
    }

    @Test fun schemaErrorIsClassifiedWithoutRepeatingOrLeakingServerText() = runBlocking {
        server.enqueue(badRequest("Invalid response_json_schema: private-photo-content $fakeKey"))
        val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
        assertTrue(error.message.orEmpty().contains("JSON Schema"))
        assertFalse(error.message.orEmpty().contains(fakeKey))
        assertFalse(error.message.orEmpty().contains("private-photo-content"))
        assertEquals(1, server.requestCount)
    }

    @Test fun compatibilityRetryCannotRepeatForever() = runBlocking {
        server.enqueue(badRequest("Unknown name \"response_format\" at 'generation_config'"))
        server.enqueue(badRequest("Unknown name \"response_format\" at 'generation_config'"))
        val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
        assertTrue(error.message.orEmpty().contains("responseFormat"))
        assertFalse(error.retryable)
        assertEquals(2, server.requestCount)
    }

    @Test fun disablingModePreventsCompatibilityRequest() = runBlocking {
        server.enqueue(badRequest("Unknown name \"responseFormat\" at 'generation_config'"))
        var checks = 0
        try {
            client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) {
                checks++
                check(checks == 1) { "Mode disabled" }
            }
            fail("The second consent check must abort the compatibility request")
        } catch (error: IllegalStateException) {
            assertEquals("Mode disabled", error.message)
        }
        assertEquals(2, checks)
        assertEquals(1, server.requestCount)
    }

    @Test fun malformedAndHugeErrorEnvelopesStayPrivateAndDoNotRetry() = runBlocking {
        listOf("not-json private-photo-content $fakeKey", "x".repeat(70_000)).forEach { body ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(body))
            val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
            assertTrue(error.message.orEmpty().contains("HTTP 400"))
            assertFalse(error.message.orEmpty().contains(fakeKey))
            assertFalse(error.message.orEmpty().contains("private-photo-content"))
            assertFalse(error.retryable)
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun badRequestErrorInfoIsClassifiedWithoutEchoingMetadata() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"private-photo-content","details":[{"reason":"API_KEY_INVALID","metadata":{"key":"$fakeKey"}}]}}"""))
        val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
        assertTrue(error.message.orEmpty().contains("API key недействителен"))
        assertFalse(error.message.orEmpty().contains(fakeKey))
        assertFalse(error.message.orEmpty().contains("private-photo-content"))
    }

    @Test fun badRequestFieldViolationIsClassifiedWithoutEchoingDescription() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Invalid argument","details":[{"fieldViolations":[{"field":"generation_config.max_output_tokens","description":"private-photo-content $fakeKey"}]}]}}"""))
        val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
        assertTrue(error.message.orEmpty().contains("maxOutputTokens"))
        assertFalse(error.message.orEmpty().contains(fakeKey))
        assertFalse(error.message.orEmpty().contains("private-photo-content"))
    }

    @Test fun invalidJsonIsReportedWithoutCrashingOrLeakingResponse() = runBlocking {
        server.enqueue(success("not-json-private-content"))
        val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
        assertFalse(error.retryable)
        assertFalse(error.message.orEmpty().contains("private-content"))
    }

    @Test fun invalidKeyDoesNotRetryAndServerBodyIsPrivate() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("private-photo-content $fakeKey"))
        val error = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
        assertFalse(error.retryable)
        assertTrue(error.message.orEmpty().contains("ключ", ignoreCase = true) || error.message.orEmpty().contains("key"))
        assertFalse(error.message.orEmpty().contains(fakeKey))
        assertFalse(error.message.orEmpty().contains("private-photo-content"))
        assertEquals(1, server.requestCount)
    }

    @Test fun quotaAndTemporaryServerErrorsAreRetryableWithRetryAfter() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "120"))
        val quota = failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
        assertTrue(quota.retryable)
        assertEquals(120L, quota.retryAfterSeconds)
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }.retryable)
    }

    @Test fun networkFailureCanBeRetried() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }.retryable)
    }

    @Test fun connectionTestMakesARealModelRequest() = runBlocking {
        server.enqueue(success("OK"))
        assertTrue(client.testConnection(fakeKey, "gemini-3.5-flash-lite").contains("работает"))
        assertTrue(server.takeRequest().path.orEmpty().contains(":generateContent"))
    }

    @Test fun invalidInputMakesNoNetworkRequest() = runBlocking {
        assertFalse(failure { client.analyze("", "gemini-3.5-flash-lite", image, false) }.retryable)
        assertFalse(failure { client.analyze(fakeKey, "../bad", image, false) }.retryable)
        assertFalse(failure { client.analyze(fakeKey, "gemini-3.5-flash-lite", PreparedImage("image/jpeg", byteArrayOf()), false) }.retryable)
        assertEquals(0, server.requestCount)
    }

    @Test fun consentRecheckPreventsAnOutgoingImageRequest() = runBlocking {
        var checked = false
        try {
            client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) {
                checked = true
                throw IllegalStateException("Mode was disabled while waiting")
            }
            fail("A failed consent check must abort the request")
        } catch (error: IllegalStateException) {
            assertTrue(checked)
            assertEquals("Mode was disabled while waiting", error.message)
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun cancellationReleasesGlobalRequestMutex() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = async(Dispatchers.Default) { client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) }
        // The continuation can be canceled even while a network response is pending.
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        pending.cancelAndJoin()
        server.enqueue(success())
        assertTrue(client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false).hasTasks)
    }

    @Test fun consentIsRecheckedAfterWaitingForAnotherRequest() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val first = async(Dispatchers.Default) { client.testConnection(fakeKey, "gemini-3.5-flash-lite") }
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        val enabled = AtomicBoolean(true)
        val waiting = CompletableDeferred<Unit>()
        // Keep exceptions inside the deferred: a deliberate rejection must not cancel the test scope.
        val second = async(Dispatchers.Default) {
            waiting.complete(Unit)
            runCatching {
                client.analyze(fakeKey, "gemini-3.5-flash-lite", image, false) {
                    check(enabled.get()) { "Mode was disabled before sending" }
                }
            }.exceptionOrNull()
        }
        waiting.await()
        enabled.set(false)
        first.cancelAndJoin()
        assertTrue(second.await() is IllegalStateException)
        assertEquals(1, server.requestCount)
    }

    private suspend fun failure(block: suspend () -> Unit): GeminiException {
        try {
            block()
            fail("Expected GeminiException")
        } catch (error: GeminiException) {
            return error
        }
        error("unreachable")
    }

    private fun success(text: String = VALID_ANALYSIS): MockResponse {
        val response = buildJsonObject {
            put("candidates", buildJsonArray {
                add(buildJsonObject {
                    put("finishReason", "STOP")
                    put("content", buildJsonObject {
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", text) }) })
                    })
                })
            })
        }
        return MockResponse().setHeader("Content-Type", "application/json").setBody(response.toString())
    }

    private fun badRequest(message: String): MockResponse = MockResponse().setResponseCode(400)
        .setHeader("Content-Type", "application/json").setBody(buildJsonObject {
            put("error", buildJsonObject { put("code", 400); put("status", "INVALID_ARGUMENT"); put("message", message) })
        }.toString())

    companion object {
        private const val VALID_ANALYSIS = """{"subject":"Математика","has_tasks":true,"cards":[{"question_number":"32","title":"Устойчивость знака","answer":"Если f непрерывна и f(a) ≠ 0, она сохраняет знак в окрестности a.","important":"f(a) > 0 ⇒ f(x) > 0","confidence":"high"}],"skip_reason":""}"""
        private const val VALID_TRANSCRIPT = """{"subject":"Математика","has_tasks":true,"tasks":[{"question_number":"1","title":"Вычисления","instruction":"Вычислите","items":[{"id":"item_1","label":"","source_text":"2 + 2","readable":true},{"id":"item_2","label":"","source_text":"3 × 3","readable":true}]}],"skip_reason":""}"""
        private const val VALID_SOLUTION = """{"source_complete":true,"source_issue":"","answers":[{"source_id":"item_1","answer":"4","important":"","confidence":"high"},{"source_id":"item_2","answer":"9","important":"","confidence":"high"}]}"""
    }
}
