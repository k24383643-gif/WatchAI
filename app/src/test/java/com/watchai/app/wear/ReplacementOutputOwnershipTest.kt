package com.watchai.app.wear

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplacementOutputOwnershipTest {
    @Test fun cleanupRequiresOwnPackageExactAlbumAndExactGeneratedFilename() {
        val pkg = "com.watchai.app"
        val name = "WA_J000023_C001.png"
        assertTrue(WatchSyncCoordinator.isOwnedReplacementOutput(pkg, name, pkg, "Pictures/Watch AI/", name))
        assertFalse(WatchSyncCoordinator.isOwnedReplacementOutput(pkg, name, "other.package", "Pictures/Watch AI/", name))
        assertFalse(WatchSyncCoordinator.isOwnedReplacementOutput(pkg, name, pkg, "DCIM/Camera/", name))
        assertFalse(WatchSyncCoordinator.isOwnedReplacementOutput(pkg, name, pkg, "Pictures/Unrelated/", name))
        assertFalse(WatchSyncCoordinator.isOwnedReplacementOutput(pkg, name, pkg, "Pictures/Watch AI/", "WA_unrelated.png"))
        assertFalse(WatchSyncCoordinator.isOwnedReplacementOutput(pkg, "camera.jpg", pkg, "Pictures/Watch AI/", "camera.jpg"))
        assertFalse(WatchSyncCoordinator.isOwnedReplacementOutput(pkg, name, null, "Pictures/Watch AI/", name))
    }
}
