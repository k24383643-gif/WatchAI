package com.watchai.app.settings

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException

private val Context.watchSettings by preferencesDataStore("watch_ai_settings")

@Serializable
data class AppSettings(
    val enabled: Boolean = false,
    val sessionId: Long = 0,
    val sessionStartedAt: Long = 0,
    val model: String = "gemini-3.5-flash-lite",
    val accurate: Boolean = false,
    val camera: Boolean = true,
    val screenshots: Boolean = false,
    val otherFolders: String = "",
    val maxCards: Int = 40,
    val notifications: Boolean = true,
    val mobileData: Boolean = false,
    val cancelRunningOnDisable: Boolean = true,
    val apiStatus: String = "Не проверен",
    val directWatchSync: Boolean = true,
)

class SettingsStore(context: Context) {
    private val store = context.applicationContext.watchSettings
    private val key = stringPreferencesKey("settings_json")
    private val json = Json { ignoreUnknownKeys = true }
    val flow: Flow<AppSettings> = store.data.catch { e ->
        if (e is IOException) emit(androidx.datastore.preferences.core.emptyPreferences()) else throw e
    }.map { prefs -> prefs[key]?.let { runCatching { json.decodeFromString<AppSettings>(it) }.getOrNull() } ?: AppSettings() }
    suspend fun current() = flow.first()
    suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs ->
            val previous = prefs[key]?.let { runCatching { json.decodeFromString<AppSettings>(it) }.getOrNull() } ?: AppSettings()
            val next = transform(previous)
            prefs[key] = json.encodeToString(next.copy(maxCards = next.maxCards.coerceIn(1, 100)))
        }
    }
}
