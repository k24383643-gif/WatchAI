package com.watchai.app

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.watchai.app.gemini.GeminiResponseParser
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit metadata lookup: outputs only public model names, never headers or credentials. */
@RunWith(AndroidJUnit4::class)
class GeminiModelCatalogInstrumentedTest {
    @Test fun listGenerateContentModels() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("watchai_models") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val key = instrumentation.targetContext.graph.keys.read()
        assumeTrue(key.isNotBlank())
        val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
        try {
            val request = Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100")
                .header("x-goog-api-key", key).build()
            http.newCall(request).execute().use { response ->
                assertTrue("Model catalog HTTP ${response.code}", response.isSuccessful)
                val source = requireNotNull(response.body).source()
                source.request(1_000_001)
                assertTrue("Catalog too large", source.buffer.size <= 1_000_000)
                val root = GeminiResponseParser.json.parseToJsonElement(source.readUtf8()).jsonObject
                val names = root["models"]?.jsonArray.orEmpty().mapNotNull { entry ->
                    val model = entry as? JsonObject ?: return@mapNotNull null
                    if (model["supportedGenerationMethods"]?.jsonArray.orEmpty().none { it.jsonPrimitive.contentOrNull == "generateContent" }) return@mapNotNull null
                    model["name"]?.jsonPrimitive?.contentOrNull?.takeIf { Regex("models/[A-Za-z0-9._-]{1,120}").matches(it) }
                }
                instrumentation.sendStatus(0, Bundle().apply { putString("watchai_models", names.joinToString("\n")) })
            }
        } finally { http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }
    }
}
