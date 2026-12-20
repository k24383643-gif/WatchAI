package com.watchai.app.monitoring

import com.watchai.app.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoPolicyTest {
    private val active = AppSettings(enabled = true, sessionId = 7, sessionStartedAt = 1_700_000_000_543L)

    @Test fun offNeverAcceptsNewPhotos() {
        assertFalse(accepts(active.copy(enabled = false)))
    }

    @Test fun onAcceptsANewCameraImage() {
        assertTrue(accepts())
    }

    @Test fun olderDateAddedIsIgnoredEvenWithANewerGeneration() {
        assertFalse(accepts(dateAdded = active.sessionStartedAt / 1000 - 1))
    }

    @Test fun baselineGenerationRejectsImagesFromTheSameSecondBeforeActivation() {
        assertFalse(accepts(dateAdded = active.sessionStartedAt / 1000, generation = 100))
        assertFalse(accepts(dateAdded = active.sessionStartedAt / 1000, generation = 99))
        assertTrue(accepts(dateAdded = active.sessionStartedAt / 1000, generation = 101))
    }

    @Test fun pendingAndEmptyImagesWaitForAnotherScan() {
        assertFalse(accepts(pending = true))
        assertFalse(accepts(size = 0))
        assertFalse(accepts(size = -1))
        assertTrue(accepts(pending = false, size = 4096))
    }

    @Test fun cameraMatchingUsesAPathBoundary() {
        assertTrue(accepts(path = "DCIM/Camera/"))
        assertTrue(accepts(path = "dcim\\CAMERA\\"))
        assertFalse(accepts(path = "DCIM/CameraBackup/"))
        assertFalse(accepts(path = "Pictures/Camera/"))
        assertFalse(accepts(path = "DCIM/Camera/Subfolder/"))
        assertFalse(accepts(active.copy(camera = false)))
    }

    @Test fun screenshotsRequireExplicitOptIn() {
        for (path in listOf("DCIM/Screenshots/", "Pictures/Screenshots/")) {
            assertFalse(accepts(path = path))
            assertTrue(accepts(active.copy(screenshots = true), path = path))
        }
        assertFalse(accepts(active.copy(screenshots = true), path = "Pictures/ScreenshotsBackup/"))
    }

    @Test fun userSelectedFoldersIncludeOnlyTheirDescendants() {
        val configured = active.copy(otherFolders = "Pictures/Notes; DCIM/Assignments\n Pictures/School")
        assertTrue(accepts(configured, path = "Pictures/Notes/"))
        assertTrue(accepts(configured, path = "Pictures/Notes/Math/"))
        assertTrue(accepts(configured, path = "DCIM/Assignments/"))
        assertTrue(accepts(configured, path = "Pictures/School/"))
        assertFalse(accepts(configured, path = "Pictures/NotesPrivate/"))
        assertFalse(accepts(configured, path = "Pictures/Unrelated/"))
    }

    @Test fun generatedCardsAreExcludedEvenWhenABroadFolderIsOptedIn() {
        val configured = active.copy(otherFolders = "Pictures; Pictures/Watch AI; Pictures/Watch AI/Subfolder")
        for (path in listOf("Pictures/Watch AI/", "pictures/watch ai", "PICTURES\\WATCH AI\\Subfolder\\")) {
            assertFalse("Must never resubmit own card folder: $path", accepts(configured, path = path))
        }
        assertTrue(accepts(configured, path = "Pictures/Watch AI Notes/"))
    }

    @Test fun repeatedEventsAndProcessRestartKeepTheSameIdentity() {
        val first = PhotoPolicy.identity("external_primary", "version-a", 123, 101)
        val nextEvent = PhotoPolicy.identity("external_primary", "version-a", 123, 101)
        val afterProcessRestart = PhotoPolicy.identity("external_primary", "version-a", 123, 101)
        assertEquals(first, nextEvent)
        assertEquals(first, afterProcessRestart)
        // A database unique index on this key rejects repeated events without depending on time.
        assertEquals(1, setOf(first, nextEvent, afterProcessRestart).size)
    }

    @Test fun identitySeparatesDifferentVolumesAndRebuiltMediaLibraries() {
        val original = PhotoPolicy.identity("external_primary", "version-a", 123, 101)
        assertNotEquals(original, PhotoPolicy.identity("external_secondary", "version-a", 123, 101))
        assertNotEquals(original, PhotoPolicy.identity("external_primary", "version-b", 123, 101))
        assertNotEquals(original, PhotoPolicy.identity("external_primary", "version-a", 124, 101))
        assertNotEquals(original, PhotoPolicy.identity("external_primary", "version-a", 123, 102))
    }

    @Test fun tenQuickPhotosProduceTenStableIdentitiesWithoutDroppingAny() {
        val identities = (1L..10L).map { index ->
            assertTrue(accepts(generation = 100 + index))
            PhotoPolicy.identity("external_primary", "version-a", 500 + index, 100 + index)
        }
        assertEquals(10, identities.toSet().size)
    }

    private fun accepts(
        settings: AppSettings = active,
        path: String = "DCIM/Camera/",
        dateAdded: Long = active.sessionStartedAt / 1000 + 1,
        generation: Long = 101,
        size: Long = 4096,
        pending: Boolean = false,
    ) = PhotoPolicy.accepts(settings, path, dateAdded, generation, 100, size, pending)
}
