package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 D1 Bluetooth release/reacquire wiring pins (source-order style of
 * BluetoothRouteDenialWiringTest / AudioRouteResampleWiringTest).
 *
 * The pure decision table lives in BluetoothAudioRoutePolicyTest (sip-api).
 * These pins fail loudly if the engine stops using the decisions:
 *  - leaving Bluetooth actually clears the communication device
 *    (clearCommunicationDevice, not the reflective null setCommunicationDevice
 *    that API 31+ rejects);
 *  - a Bluetooth re-acquire after a leave re-asserts the communication device
 *    BEFORE the SDK output device is applied, so its stream restart opens on a
 *    live SCO link;
 *  - #576 is preserved: audioRouteChanged only after an actual release, and a
 *    stuck Bluetooth comm device is still reported honestly;
 *  - honest route classes come from the comm-device observation, so a
 *    "matched" Bluetooth confirmation cannot be published while Android is not
 *    on Bluetooth.
 */
class BluetoothRouteReacquireWiringTest {

    private val engine: String = listOf(
        // #22: LinphoneEngine lives in :engine-linphone now.
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    private fun body(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing declaration: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end", to > from)
        return source.substring(from, to)
    }

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    private val applyAudioRoute: String by lazy {
        body(
            engine,
            "private fun applyAudioRoute(key: String?, route: AudioRoute, mayRetry: Boolean) {",
            "\n    /** True when Android's communication device is a Bluetooth SCO/BLE headset. */"
        )
    }

    private val releaseFn: String by lazy {
        body(
            engine,
            "private fun releaseBluetoothCommDeviceIfNeeded(",
            "\n    /**\n     * Additive #56 publishing"
        )
    }

    private val publishFn: String by lazy {
        body(
            engine,
            "private fun publishAudioRouteReport(",
            "\n    private fun selectAudioDevices("
        )
    }

    @Test
    fun release_clearsCommunicationDeviceInsteadOfReflectiveNullSet() {
        assertTrue(
            "API 31+ release must use the documented clearCommunicationDevice()",
            releaseFn.contains("clearCommunicationDevice()")
        )
        assertFalse(
            "setCommunicationDevice(null) is rejected on API 31+ and must be gone",
            engine.contains("\"setCommunicationDevice\", AudioDeviceInfo::class.java")
        )
        // #576 log shape stays (device proof parses it).
        assertTrue(
            "existing release log line must stay",
            releaseFn.contains("bluetooth comm device release requested: released=")
        )
        // The verdict comes from the post read, never the API return value.
        assertTrue(
            "release verdict must come from the post-attempt comm-device read",
            releaseFn.contains("BluetoothAudioRoutePolicy.releaseOutcome(")
        )
    }

    @Test
    fun reacquire_reassertsCommunicationDeviceBeforeApplyingSdkOutput() {
        assertTrue(
            "engine must consult the reacquire decision",
            applyAudioRoute.contains("BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(")
        )
        assertTrue(
            "engine must re-assert the communication device",
            applyAudioRoute.contains("reassertBluetoothCommunicationDevice()")
        )
        assertBefore(
            applyAudioRoute,
            "BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(",
            "call.outputAudioDevice = output",
            "SCO must be re-asserted before the SDK output device restarts the stream"
        )
        // The legacy-only path must remain for pre-31.
        assertTrue(
            "pre-31 legacy SCO start must remain",
            engine.contains("startBluetoothSco()")
        )
    }

    // #1357: on Android 11 isBluetoothScoOn follows the app's own flag, so every way
    // out of Bluetooth must reset it, or the call looks stuck on the headset.
    @Test
    fun android11_leavingBluetoothResetsTheScoFlag() {
        val release = body(engine, "private fun releaseLegacySco(", "\n    }")
        assertTrue(release.contains("am.stopBluetoothSco()"))
        assertTrue(release.contains("am.setBluetoothScoOn(false)"))
        val routeRelease = body(engine, "private fun releaseBluetoothCommDeviceIfNeeded(", "val stillBluetooth")
        assertTrue(routeRelease.contains("releaseLegacySco(am)"))
        val clear = body(engine, "private fun clearSelectedCommDevice()", "\n    }")
        assertTrue(clear.contains("releaseLegacySco(am)"))
    }

    @Test
    fun reassert_usesAvailableCommunicationDevicesOnApi31Plus() {
        val reassertFn = body(
            engine,
            "private fun reassertBluetoothCommunicationDevice(",
            "\n    /**"
        )
        assertTrue(
            "must select a real communication device (SCO or BLE headset)",
            reassertFn.contains("availableCommunicationDevices")
        )
        assertTrue(
            "must set the selected device, never a null",
            reassertFn.contains("setCommunicationDevice(sco)")
        )
        assertTrue(
            "must clear before selecting so a stuck same-device request re-negotiates SCO",
            reassertFn.indexOf("clearCommunicationDevice()") in 0 until reassertFn.indexOf("setCommunicationDevice(sco)")
        )
        assertTrue(
            "must cover BLE headsets as well as HFP SCO",
            reassertFn.contains("TYPE_BLE_HEADSET")
        )
    }

    @Test
    fun preserved576_onlyReleasedNotifiesAudioRouteChanged() {
        assertTrue(
            "notification decision must be the pure policy",
            applyAudioRoute.contains("BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(")
        )
        assertFalse(
            "a stuck release must never notify the SDK",
            applyAudioRoute.contains("if (btRelease == BtCommRelease.RELEASED)")
        )
    }

    @Test
    fun preservedStuckHonesty_andHonestBluetoothConfirmation() {
        assertTrue(
            "stuck Bluetooth must still be surfaced honestly",
            publishFn.contains("audio route reported unavailable: bluetooth comm device still active")
        )
        assertTrue(
            "published classes must pass through the honest policy",
            publishFn.contains("BluetoothAudioRoutePolicy.honestRouteClasses(")
        )
        assertTrue(
            "the comm-device observation must feed the report",
            applyAudioRoute.contains("commDeviceIsBluetooth = commDeviceIsBluetooth")
        )
        assertTrue(
            "an unproven reacquire must suppress confirmation",
            publishFn.contains("linkUnproven")
        )
        assertTrue(
            "linkUnproven must be derived from cycle LEFT + refused re-assert",
            applyAudioRoute.contains("cycleBefore == BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH && !reassertAccepted")
        )
    }
}
