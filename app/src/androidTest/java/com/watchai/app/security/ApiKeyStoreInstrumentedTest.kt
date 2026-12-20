package com.watchai.app.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApiKeyStoreInstrumentedTest {
    @Test fun encryptedKeySurvivesNewStoreAndCanBeCleared() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = ApiKeyStore(context)
        val previous = store.read()
        val value = "instrumentation-test-key-not-a-real-secret"
        try {
            store.save(value)
            assertTrue(store.hasKey())
            assertTrue("Сохранённый тестовый ключ должен читаться новым экземпляром", ApiKeyStore(context).read() == value)
            val encrypted = File(context.noBackupFilesDir, "gemini_api_key.enc").readBytes()
            assertFalse(encrypted.toString(Charsets.ISO_8859_1).contains(value))
            store.save("")
            assertFalse(store.hasKey())
            assertTrue(store.read().isEmpty())
        } finally { store.save(previous) }
    }
}
