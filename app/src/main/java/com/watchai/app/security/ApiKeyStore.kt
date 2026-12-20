package com.watchai.app.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only ciphertext is persisted, in a directory Android excludes from backups. */
class ApiKeyStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "gemini_api_key.enc"))

    @Synchronized
    fun read(): String {
        if (!file.baseFile.exists()) return ""
        return try {
            val bytes = file.openRead().use { stream ->
                DataInputStream(stream).use { input ->
                    check(input.readInt() == VERSION)
                    val ivLength = input.readInt()
                    check(ivLength == 12)
                    val iv = ByteArray(ivLength).also(input::readFully)
                    val encryptedLength = input.readInt()
                    check(encryptedLength in 16..MAX_SECRET_BYTES + 16)
                    val encrypted = ByteArray(encryptedLength).also(input::readFully)
                    check(input.read() == -1)
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                    cipher.updateAAD(AAD)
                    cipher.doFinal(encrypted)
                }
            }
            try { bytes.toString(Charsets.UTF_8) } finally { bytes.fill(0) }
        } catch (error: Exception) {
            // A lost/invalidated key is recoverable by re-entering it; never log the encrypted payload.
            ""
        }
    }

    @Synchronized
    fun save(value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            file.delete()
            return
        }
        require(trimmed.length <= MAX_SECRET_BYTES && trimmed.all { it > ' ' && it.code < 127 }) {
            "API key должен содержать только печатные латинские символы без пробелов."
        }
        val plain = trimmed.toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val encrypted = try {
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(AAD)
            cipher.doFinal(plain)
        } finally { plain.fill(0) }
        val record = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeInt(VERSION)
                output.writeInt(cipher.iv.size)
                output.write(cipher.iv)
                output.writeInt(encrypted.size)
                output.write(encrypted)
            }
            buffer.toByteArray()
        }
        var output: java.io.FileOutputStream? = null
        try {
            output = file.startWrite()
            output.write(record)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw IllegalStateException("Не удалось сохранить API key в защищённом хранилище.", error)
        }
    }

    fun hasKey(): Boolean = read().isNotBlank()

    private fun key(): SecretKey = synchronized(keyLock) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        ).apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build())
        }.generateKey()
    }

    companion object {
        private const val ALIAS = "watch_ai_gemini_api_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val VERSION = 1
        private const val MAX_SECRET_BYTES = 4096
        private val AAD = "com.watchai.app:gemini-key:v1".toByteArray(Charsets.UTF_8)
        private val keyLock = Any()
    }
}
