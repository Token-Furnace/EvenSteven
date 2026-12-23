package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #970: a denied camera permission on the Video button must say so (source pin). */
class CameraDeniedMessageTest {
    @Test
    fun deniedCameraShowsMessage() {
        val source = File("src/main/java/org/evensteven/phone/ui/MainActivity.kt").readText()
        val launcher = source.substringAfter("val cameraPermissionLauncher")
            .substringBefore("val placeCallAndCloseDialpad")
        assertTrue(launcher.contains("R.string.in_call_camera_permission_denied"))
    }
}
