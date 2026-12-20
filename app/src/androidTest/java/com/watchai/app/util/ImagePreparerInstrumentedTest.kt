package com.watchai.app.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImagePreparerInstrumentedTest {
    @Test fun jpegIsSentWithExifOrientationApplied() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "image-preparer-exif-test.jpg")
        try {
            Bitmap.createBitmap(300, 150, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.WHITE)
                file.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.JPEG, 95, it)) }
                recycle()
            }
            ExifInterface(file.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val prepared = ImagePreparer(context).prepare(Uri.fromFile(file))
            assertEquals("image/jpeg", prepared.mimeType)
            val bitmap = BitmapFactory.decodeByteArray(prepared.bytes, 0, prepared.bytes.size)
            assertEquals(150, bitmap.width)
            assertEquals(300, bitmap.height)
            bitmap.recycle()
        } finally { file.delete() }
    }
}
