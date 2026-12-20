package com.watchai.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import com.watchai.app.gemini.GeminiClient
import com.watchai.app.gemini.GeminiException
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class PreparedImage(val mimeType: String, val bytes: ByteArray)

class ImagePreparer(private val context: Context) {
    suspend fun prepare(uri: Uri): PreparedImage = withContext(Dispatchers.IO) {
        var bitmap: Bitmap? = null
        try {
            ensureActive()
            // ImageDecoder applies embedded EXIF orientation (including mirrored images) and
            // decodes HEIF/HEIC with the device codec, without loading the full original bitmap.
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val width = info.size.width
                val height = info.size.height
                if (width <= 0 || height <= 0) throw IOException("Invalid image dimensions")
                val ratio = min(1.0, min(MAX_EDGE.toDouble() / maxOf(width, height),
                    sqrt(MAX_PIXELS.toDouble() / (width.toDouble() * height))))
                decoder.setTargetSize(maxOf(1, (width * ratio).roundToInt()), maxOf(1, (height * ratio).roundToInt()))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                decoder.isMutableRequired = false
                // Default strict handling rejects partially written/corrupt files.
            }
            ensureActive()
            if (bitmap!!.hasAlpha()) {
                val flattened = Bitmap.createBitmap(bitmap!!.width, bitmap!!.height, Bitmap.Config.ARGB_8888)
                Canvas(flattened).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(bitmap!!, 0f, 0f, null)
                }
                bitmap!!.recycle()
                bitmap = flattened
            }
            var quality = 94
            repeat(8) {
                ensureActive()
                val bytes = ByteArrayOutputStream().use { output ->
                    if (!bitmap!!.compress(Bitmap.CompressFormat.JPEG, quality, output)) throw IOException("Encoding failed")
                    output.toByteArray()
                }
                if (bytes.isNotEmpty() && bytes.size <= GeminiClient.MAX_IMAGE_BYTES) {
                    return@withContext PreparedImage("image/jpeg", bytes)
                }
                if (quality > 86) {
                    quality -= 4
                } else {
                    val old = bitmap!!
                    if (maxOf(old.width, old.height) <= 2400) {
                        throw GeminiException("Слишком большое изображение. Выберите менее насыщенную фотографию.", false)
                    }
                    bitmap = Bitmap.createScaledBitmap(old, (old.width * 0.85).roundToInt(), (old.height * 0.85).roundToInt(), true)
                    if (bitmap !== old) old.recycle()
                }
            }
            throw GeminiException("Не удалось подготовить фотографию допустимого размера.", false)
        } catch (error: SecurityException) {
            throw GeminiException("Нет доступа к фотографии. Предоставьте полный доступ к фото в настройках Android.", false)
        } catch (error: IOException) {
            throw GeminiException("Фотография недоступна, повреждена или ещё записывается. Попробуйте повторить обработку.", true)
        } catch (error: OutOfMemoryError) {
            throw GeminiException("Недостаточно памяти для фотографии. Освободите память и повторите обработку.", false)
        } finally {
            bitmap?.recycle()
        }
    }

    companion object {
        private const val MAX_EDGE = 5120
        private const val MAX_PIXELS = 16_000_000
    }
}
