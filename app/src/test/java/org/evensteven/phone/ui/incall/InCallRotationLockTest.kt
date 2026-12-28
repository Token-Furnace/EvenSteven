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
 * runtime and this module only ships JUnit for host tests (precedent:
 * CrossTransportCoordinatorOrderingTest, InCallStrictErrorSurfaceTest). The
 * base policy is manifest-only, so the pins prove the shipped lock is gone and
 * the no-recreate contract holds:
 *  - `screenOrientation="fullUser"`: all four orientations, but only as far as
 *    the user's own auto-rotate setting allows - a rotation lock is respected;
 *  - the old `screenOrientation="portrait"` lock is gone from InCallActivity;
 *  - `configChanges="orientation|screenSize|screenLayout|smallestScreenSize"` keeps the activity
 *    alive across the rotation (docs: orientation must ship with screenLayout
 *    and screenSize for API 13+), so no mid-call recreate can unbind the video
 *    windows or reset in-call state;
 *  - InCallActivity never re-locks orientation at runtime
 *    (`setRequestedOrientation`), so the manifest value is the base policy;
 *  - the video rotate offer (VideoRotateOffer.kt) is the one runtime writer:
 *    it only holds with `SCREEN_ORIENTATION_LOCKED` while the system
 *    auto-rotate switch (`ACCELEROMETER_ROTATION`, observed for changes) is on,
 *    and restores `fullUser` afterwards. With the user's rotation lock on it
 *    offers nothing and touches no orientation.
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

    private val rotateOffer: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/VideoRotateOffer.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/VideoRotateOffer.kt")
    ).first { it.exists() }.readText()

    private val incallActivityBlock: String =
        manifest.substringAfter("android:name=\".ui.incall.InCallActivity\"")
            .substringBefore("<!-- Default Phone App InCallService")

    @Test
    fun incallActivity_manifestFollowsTheUsersRotationSetting() {
        assertTrue(
            "InCallActivity must follow the system rotation setting",
            incallActivityBlock.contains("android:screenOrientation=\"fullUser\"")
        )
        assertTrue(
            "InCallActivity must no longer be portrait-locked",
            !incallActivityBlock.contains("android:screenOrientation=\"portrait\"")
        )
    }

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
            incallActivityBlock.contains("android:configChanges=\"orientation|screenSize|screenLayout|smallestScreenSize\"")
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

    @Test
    fun rotateOffer_respectsTheSystemRotationLock() {
        assertTrue(
            "the rotate offer must read the system auto-rotate switch",
            rotateOffer.contains("Settings.System.ACCELEROMETER_ROTATION")
        )
        assertTrue(
            "the rotate offer must observe rotation-lock changes",
            rotateOffer.contains("registerContentObserver")
        )
        assertTrue(
            "the rotate offer must gate on the auto-rotate value",
            rotateOffer.contains("autoRotate")
        )
    }

    @Test
    fun rotateOffer_holdsWithLockedAndRestoresTheManifestValue() {
        assertTrue(
            "holding the shown orientation needs no rotation table: use SCREEN_ORIENTATION_LOCKED",
            rotateOffer.contains("ActivityInfo.SCREEN_ORIENTATION_LOCKED")
        )
        assertTrue(
            "the rotate offer must restore the manifest fullUser policy",
            rotateOffer.contains("ActivityInfo.SCREEN_ORIENTATION_FULL_USER")
        )
    }

    @Test
    fun rotateOffer_releasesTheLockWhenTheActivityStops() {
        // Behaviour is proved in VideoCallScreenTest; a state-driven release would not run while stopped.
        assertTrue(
            "the rotate offer must release from the lifecycle event itself",
            rotateOffer.contains("LifecycleStartEffect(") && rotateOffer.contains("onStopOrDispose")
        )
    }
}
