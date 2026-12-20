package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #643 in-call screen portrait-lock: rotation during a call must work and must
 * never drop or end the call.
 *
 * A JVM source/manifest pin is used because `InCallActivity` needs an Android
 * runtime and this module only ships JUnit for host tests (precedent:
 * CrossTransportCoordinatorOrderingTest, InCallStrictErrorSurfaceTest). The
 * fix itself is manifest-only, so the pins prove the shipped lock is gone and
 * the no-recreate contract holds:
 *  - `screenOrientation="fullSensor"`: the device sensor decides, any of the
 *    four orientations (portrait + landscape, both directions) - the sensor is
 *    used even if the user locked sensor-based rotation;
 *  - the old `screenOrientation="portrait"` lock is gone from InCallActivity;
 *  - `configChanges="orientation|screenSize|screenLayout"` keeps the activity
 *    alive across the rotation (docs: orientation must ship with screenLayout
 *    and screenSize for API 13+), so no mid-call recreate can unbind the video
 *    windows or reset in-call state;
 *  - InCallActivity never re-locks orientation at runtime
 *    (`setRequestedOrientation`), so the manifest value is the single policy.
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
    fun incallActivity_manifestAllowsSensorRotation() {
        assertTrue(
            "InCallActivity must follow the device sensor for any orientation",
            incallActivityBlock.contains("android:screenOrientation=\"fullSensor\"")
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
    fun incallActivity_neverRelocksOrientationAtRuntime() {
        assertTrue(
            "InCallActivity must not override the manifest orientation policy at runtime",
            !incall.contains("setRequestedOrientation")
        )
        assertTrue(
            "InCallActivity must not carry a second orientation lock",
            !incall.contains("SCREEN_ORIENTATION_PORTRAIT")
        )
    }
}
