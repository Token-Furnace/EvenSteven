package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 wiring pins (source-order style of BluetoothPreselectWiringTest):
 * Speaker -> Phone lands on Bluetooth (S20 repro, present without #891).
 *
 * Mechanism: applying EARPIECE from SPEAKER can transiently miss its
 * playback selection (output == null). The fallback branch then applies
 * the core default output — the Bluetooth device on a headset-connected
 * call — the release check runs for the APPLIED (Bluetooth) route and
 * correctly does nothing, an unavailable shape is published, and NO
 * retry ever re-drives the requested EARPIECE route (the existing
 * delayed retry is Bluetooth-request-only). The user stays on Bluetooth
 * behind "Switch didn't work" until a manual re-tap happens to select.
 *
 * Fix pinned here: reload+reselect on missing output for ANY route, one
 * delayed requested-route retry after a cross-route fallback, and the
 * same retry armed on a post-apply comm mismatch (non-Bluetooth applied
 * while the comm device reads Bluetooth). Device proof (Speaker->Phone
 * lands earpiece on the S20 repro script) is owed by the coordinators.
 */
class BluetoothNonBtFallbackRetryWiringTest {

    private val engine: String = listOf(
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

    private val applyFn: String = body(
        engine,
        "private fun applyAudioRoute(key: String?, route: AudioRoute, mayRetry: Boolean) {",
        "\n    /** True when Android's communication device is a Bluetooth SCO/BLE headset. */"
    )

    @Test
    fun missingOutput_reloadsForAnyRouteNotJustBluetooth() {
        assertTrue(
            "reload+reselect must gate on the pure missing-output decision",
            applyFn.contains("shouldReloadForMissingOutput(selection.output != null)")
        )
        assertFalse(
            "the reload must no longer be Bluetooth-route-only",
            applyFn.contains("route == AudioRoute.BLUETOOTH && selection.output == null")
        )
        assertBefore(
            applyFn,
            "shouldReloadForMissingOutput(selection.output != null)",
            "val fallback =",
            "the reload+reselect must run before the fallback output is taken"
        )
    }

    @Test
    fun fallbackToDifferentRoute_schedulesRequestedRouteRetry() {
        assertTrue(
            "fallback must consult the requested-route retry decision",
            applyFn.contains("shouldRetryRequestedRouteAfterFallback(")
        )
        assertTrue(
            "the retry must re-apply the REQUESTED route, not Bluetooth",
            applyFn.contains("scheduleRequestedRouteRetry(key, call, route)")
        )
        val retryFn = body(
            engine,
            "private fun scheduleRequestedRouteRetry(key: String, call: Call?, route: AudioRoute) {",
            "\n    /**\n     * Additive #56 publishing:"
        )
        assertTrue(
            "the retry must reload the device list before re-applying",
            retryFn.contains("core.reloadSoundDevices()")
        )
        assertTrue(
            "the retry must be single-shot (mayRetry=false bounds the chain)",
            retryFn.contains("applyAudioRoute(key, route, mayRetry = false)")
        )
    }

    @Test
    fun commMismatch_afterApply_armsRequestedRouteRetryInBothBranches() {
        // One arm call in the fallback branch, one in the main branch,
        // both after their publishes.
        val arms = applyFn.split("armRequestedRouteRetryOnMismatch(").size - 1
        assertTrue("expected 2 mismatch-arm call sites (fallback + main), found $arms", arms == 2)
        val armFn = body(
            engine,
            "private fun armRequestedRouteRetryOnMismatch(",
            "\n    /**\n     * #831: one delayed re-apply of the requested route"
        )
        assertTrue(
            "the arm must go through the pure mismatch decision",
            armFn.contains("shouldArmRouteRetryOnCommMismatch(")
        )
        assertTrue(
            "the arm must schedule the requested-route retry",
            armFn.contains("scheduleRequestedRouteRetry(k, calls[k], route)")
        )
    }
}
