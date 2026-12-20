package com.watchai.app.monitoring

import android.Manifest
import android.app.Application
import com.watchai.app.util.Permissions
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PhotoPermissionTest {
    @Test fun partialSelectionDoesNotPassTheAutomaticMonitoringGate() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        shadowOf(context).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertTrue(Permissions.hasPartialPhotoAccess(context))
        assertFalse(Permissions.hasFullPhotoAccess(context))
    }

    @Test fun fullLibraryGrantIsRequiredAndRevocationIsObserved() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        assertTrue(Permissions.hasFullPhotoAccess(context))
        shadowOf(context).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        assertFalse(Permissions.hasFullPhotoAccess(context))
    }
}
