package com.watchai.app.storage

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ImageSaverTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun pngIsPublishedInAlbumAndRetryReusesTheSameUri() {
        val bitmap = Bitmap.createBitmap(1080, 1080, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(3, 8, 20)) }
        val saver = ImageSaver(context)
        var saved: String? = null
        try {
            val name = "WA_TEST_${UUID.randomUUID()}.png"
            val uri = saver.save(bitmap, name)
            saved = uri.toString()
            assertEquals(uri, saver.save(bitmap, name))
            context.contentResolver.query(uri, arrayOf(MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.IS_PENDING), null, null, null)!!.use { cursor ->
                cursor.moveToFirst()
                assertEquals("image/png", cursor.getString(0))
                assertEquals(ImageSaver.ALBUM_PATH, cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
            }
            val decoded = context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it) }
            assertNotNull(decoded)
            assertEquals(1080, decoded!!.width)
            assertEquals(1080, decoded.height)
            decoded.recycle()
        } finally {
            saved?.let(saver::delete)
            bitmap.recycle()
        }
    }

    @Test fun incompletePendingPngIsReplacedRatherThanReused() {
        val saver = ImageSaver(context)
        val name = "WA_TEST_${UUID.randomUUID()}.png"
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val broken = context.contentResolver.insert(collection, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, ImageSaver.ALBUM_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        })!!
        context.contentResolver.openOutputStream(broken)!!.use { it.write(byteArrayOf(1, 2, 3)) }
        val bitmap = Bitmap.createBitmap(1080, 1080, Bitmap.Config.ARGB_8888)
        var saved: String? = null
        try {
            val complete = saver.save(bitmap, name)
            saved = complete.toString()
            assertNotEquals(broken, complete)
        } finally {
            saved?.let(saver::delete)
            // save() already removes the broken row. Deleting its stale item URI again
            // can throw SecurityException on Android 16; a scoped collection delete is idempotent.
            context.contentResolver.delete(collection, "${MediaStore.Images.Media._ID} = ?",
                arrayOf(android.content.ContentUris.parseId(broken).toString()))
            bitmap.recycle()
        }
    }
}
