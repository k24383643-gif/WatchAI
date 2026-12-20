package com.watchai.app.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import java.io.DataInputStream
import java.io.IOException
import java.util.zip.CRC32

/** Publishes complete PNGs and recovers a worker retry by deterministic name + album. */
class ImageSaver(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val ownerPackage = context.packageName
    private val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    fun save(bitmap: Bitmap, displayName: String, dateTaken: Long = System.currentTimeMillis()): Uri = synchronized(SAVE_LOCK) {
        require(!bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0) { "Пустая карточка" }
        require(displayName.endsWith(".png", ignoreCase = true) && '/' !in displayName && '\\' !in displayName) {
            "Некорректное имя PNG"
        }
        findExisting(displayName).forEach { existing ->
            if (!existing.pending && validPng(existing.uri, bitmap.width, bitmap.height)) return@synchronized existing.uri
            // An interrupted IS_PENDING write belongs to us and must never reach Gallery.
            resolver.delete(existing.uri, null, null)
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
            put(MediaStore.Images.Media.WIDTH, bitmap.width)
            put(MediaStore.Images.Media.HEIGHT, bitmap.height)
            put(MediaStore.Images.Media.DATE_TAKEN, dateTaken)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("Галерея не создала файл карточки")
        try {
            resolver.openOutputStream(uri, "w")?.use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) throw IOException("Не удалось записать PNG")
                stream.flush()
            } ?: throw IOException("Галерея не открыла карточку для записи")
            if (!validPng(uri, bitmap.width, bitmap.height)) throw IOException("Проверка сохранённой PNG не пройдена")
            val published = resolver.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null)
            if (published != 1) throw IOException("Не удалось опубликовать карточку в галерее")
            uri
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    fun delete(uri: String) {
        resolver.delete(Uri.parse(uri), null, null)
    }

    private data class Existing(val uri: Uri, val pending: Boolean)

    private fun findExisting(displayName: String): List<Existing> {
        val found = mutableListOf<Existing>()
        resolver.query(
            collection,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.IS_PENDING),
            Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                    "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.RELATIVE_PATH} = ? AND ${MediaStore.Images.Media.OWNER_PACKAGE_NAME} = ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(displayName, ALBUM_PATH, ownerPackage))
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.Images.Media._ID} ASC")
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            },
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                found += Existing(ContentUris.withAppendedId(collection, cursor.getLong(0)), cursor.getInt(1) != 0)
            }
        }
        return found
    }

    private fun validPng(uri: Uri, expectedWidth: Int, expectedHeight: Int): Boolean = try {
        if (!validPngStructure(uri)) false else {
            // Decode the entire raster: a valid header alone does not prove a complete PNG.
            val decoded = resolver.openInputStream(uri)?.use(BitmapFactory::decodeStream)
            if (decoded == null) false else {
                val valid = decoded.width == expectedWidth && decoded.height == expectedHeight
                decoded.recycle()
                valid
            }
        }
    } catch (_: IOException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun validPngStructure(uri: Uri): Boolean = resolver.openInputStream(uri)?.use { raw ->
        val stream = DataInputStream(raw.buffered())
        val signature = ByteArray(8)
        stream.readFully(signature)
        if (!signature.contentEquals(PNG_SIGNATURE)) return@use false
        val buffer = ByteArray(8192)
        var sawHeader = false
        var sawImageData = false
        while (true) {
            val length = stream.readInt()
            if (length < 0 || length > 64 * 1024 * 1024) return@use false
            val typeBytes = ByteArray(4)
            stream.readFully(typeBytes)
            val type = String(typeBytes, Charsets.US_ASCII)
            if (!sawHeader && (type != "IHDR" || length != 13)) return@use false
            val crc = CRC32().apply { update(typeBytes) }
            var remaining = length
            while (remaining > 0) {
                val count = minOf(remaining, buffer.size)
                stream.readFully(buffer, 0, count)
                crc.update(buffer, 0, count)
                remaining -= count
            }
            if ((stream.readInt().toLong() and 0xffffffffL) != crc.value) return@use false
            if (type == "IHDR") sawHeader = true
            if (type == "IDAT") sawImageData = true
            if (type == "IEND") return@use sawHeader && sawImageData && length == 0 && stream.read() == -1
        }
        @Suppress("UNREACHABLE_CODE")
        false
    } ?: false

    companion object {
        const val ALBUM_PATH = "Pictures/Watch AI/"
        private val SAVE_LOCK = Any()
        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }
}
