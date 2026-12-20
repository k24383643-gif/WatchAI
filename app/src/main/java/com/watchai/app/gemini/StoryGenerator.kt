package com.watchai.app.gemini

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.watchai.app.security.ApiKeyStore
import com.watchai.app.settings.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A user-requested text operation, independent of automatic camera monitoring. */
internal class StoryGenerator(
    context: Context,
    private val settings: SettingsStore,
    private val keys: ApiKeyStore,
    private val gemini: GeminiClient,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    suspend fun generate(wordsText: String, topic: String): String = generate(wordsText, topic) {}

    suspend fun generate(wordsText: String, topic: String, beforeSend: suspend () -> Unit): String = withContext(Dispatchers.IO) {
        val request = EnglishStoryRequest.parse(wordsText, topic)
        val initial = settings.current()
        val key = keys.read()
        if (key.isBlank()) throw GeminiException("Сохраните Gemini API key в настройках Watch AI.", false)
        requireNetwork(initial.mobileData)
        gemini.generateStory(key, initial.model, request, beforeSend = {
            // Connectivity and settings can change while waiting for the shared request limiter.
            beforeSend()
            requireNetwork(settings.current().mobileData)
        })
    }

    private fun requireNetwork(allowMetered: Boolean) {
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true) {
            throw GeminiException("Подключитесь к интернету и нажмите «Создать рассказ» ещё раз.", true)
        }
        if (!allowMetered && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            throw GeminiException("Подключитесь к Wi-Fi или разрешите мобильный интернет в настройках Watch AI.", false)
        }
    }
}
