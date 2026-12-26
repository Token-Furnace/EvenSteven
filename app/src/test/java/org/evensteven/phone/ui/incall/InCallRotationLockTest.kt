package org.evensteven.phone.ui.incall

import android.content.pm.ActivityInfo
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #643/#1038 rotation: rotating during a call must never drop it, voice calls
 * respect the user's rotation lock (manifest `fullUser`), and only the video
 * view follows the sensor ([callScreenOrientation]).
 *
 * A JVM source/manifest pin is used because `InCallActivity` needs an Android
 * runtime and this module only ships JUnit for host tests.
 */
class InCallRotationLockTest {

    private val manifest: String = listOf(
        File("src/main/AndroidManifest.xml"),
        File("app/src/main/AndroidManifest.xml")
    ).first { it.exists() }.readText()

    private val incall: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val incallActivityBlock: String =
        manifest.substringAfter("android:name=\".ui.incall.InCallActivity\"")
            .substringBefore("<!-- Default Phone App InCallService")

    @Test
    fun incallActivity_manifestRespectsRotationLock() {
        assertTrue(
            "InCallActivity must respect the rotation lock by default",
            incallActivityBlock.contains("android:screenOrientation=\"fullUser\"")
        )
        assertTrue(
            "InCallActivity must no longer be portrait-locked",
            !incallActivityBlock.contains("android:screenOrientation=\"portrait\"")
        )
    }

    @Test
    fun incallActivity_declaresConfigChangesSoRotationDoesNotRecreate() {
        assertTrue(
            "InCallActivity must handle orientation itself so rotation never recreates mid-call",
            incallActivityBlock.contains("android:configChanges=\"orientation|screenSize|screenLayout\"")
        )
        assertTrue(
            "configChanges must cover the orientation change",
            incallActivityBlock.substringAfter("android:configChanges=\"").substringBefore("\"")
                .contains("orientation")
        )
        assertTrue(
            "configChanges must cover the screen size change (docs note for API 13+)",
            incallActivityBlock.substringAfter("android:configChanges=\"").substringBefore("\"")
                .contains("screenSize")
        )
        assertTrue(
            "configChanges must cover the screen layout change (docs note for API 13+)",
            incallActivityBlock.substringAfter("android:configChanges=\"").substringBefore("\"")
                .contains("screenLayout")
        )
    }

    @Test
    fun onlyTheVideoViewIgnoresTheRotationLock() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR, callScreenOrientation(true))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_FULL_USER, callScreenOrientation(false))
        assertTrue(incall.contains("InCallLogic.showVideoStage(primary))"))
    }
}
