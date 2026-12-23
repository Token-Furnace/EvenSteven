package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 Bluetooth preselect wiring pins (source-order style of
 * BluetoothRouteReacquireWiringTest / BluetoothRouteCallStartWiringTest).
 *
 * Defect: with a headset connected, the SDK opened both audio streams on
 * phone devices at Connected/StreamsRunning; the Bluetooth route only
 * arrived afterwards via the post-ACTIVE Telecom echo, so the streams
 * closed and reopened on Bluetooth (~0.6s lost uplink, churn). The fix
 * preselects Bluetooth while dialling (makeCall, before the first media
 * state can dispatch) and on incoming answer (before
 * acceptWithParams), gated on a listed Bluetooth playback device and on
 * BLUETOOTH_CONNECT, and never for lab-fed calls. These pins fail loudly
 * if either preselect call, its gates, or its ordering is removed.
 * Device proof (streams open once on BT, no loudspeaker ringback) is
 * owed on the S20 HFP rig — see the PR body.
 */
class BluetoothPreselectWiringTest {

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

    private val preselectFn: String by lazy {
        body(
            engine,
            "private fun preselectBluetoothDevices(key: String, call: Call) {",
            "\n    private fun applyAudioRoute("
        )
    }

    @Test
    fun preselect_gatedOnPermissionAndListedBluetoothDeviceBeforeApply() {
        assertBefore(
            preselectFn,
            "bluetoothConnectGrantedForReassert()",
            "applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)",
            "preselect must re-check BLUETOOTH_CONNECT before applying"
        )
        assertBefore(
            preselectFn,
            "selectAudioDevices(AudioRoute.BLUETOOTH",
            "applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)",
            "preselect must look for a listed Bluetooth device before applying"
        )
        assertTrue(
            "preselect must reload+reselect once while SCO is still opening",
            preselectFn.contains("core.reloadSoundDevices()")
        )
        assertTrue(
            "preselect must bail when no Bluetooth playback device is listed (no fallback/release mid-dial)",
            preselectFn.contains("if (selection.output == null) return")
        )
        assertTrue(
            "preselect must apply Bluetooth exactly once, non-retryable",
            preselectFn.contains("applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)")
        )
    }

    @Test
    fun preselect_outgoingRunsAfterLabAudioBeforeFirstMediaState() {
        val makeCallFn = body(
            engine,
            "override fun makeCall(",
            "\n    private fun Call.State.isTerminal()"
        )
        assertTrue(
            "makeCall must capture the lab-audio decision",
            makeCallFn.contains("val labActive = labAudioBegin(")
        )
        assertBefore(
            makeCallFn,
            "labAudioBegin(key, accountId, incoming = false",
            "preselectBluetoothDevices(key, call)",
            "preselect must run after the lab-audio decision in the pre-media window"
        )
        assertTrue(
            "preselect must be skipped for lab-fed calls",
            makeCallFn.contains("if (!labActive) preselectBluetoothDevices(key, call)")
        )
    }

    @Test
    fun preselect_incomingRunsBeforeAcceptWithParams() {
        val answerFn = body(
            engine,
            "override fun answer(key: String, withVideo: Boolean) {",
            "\n    override fun setVideoWindows("
        )
        assertTrue(
            "answer must capture the lab-audio decision",
            answerFn.contains("val labActive = labAudioBegin(")
        )
        assertBefore(
            answerFn,
            "preselectBluetoothDevices(key, call)",
            "call.acceptWithParams(params)",
            "preselect must run before accept opens the streams"
        )
        assertTrue(
            "preselect must be skipped for lab-fed calls",
            answerFn.contains("if (!labActive) preselectBluetoothDevices(key, call)")
        )
    }
}
