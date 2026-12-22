package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 D5 capture-probe wiring pins (source-order style of the app's
 * BluetoothRouteReacquireWiringTest / AudioRouteResampleWiringTest).
 *
 * The verdict matrix lives in [CaptureProbePolicyTest] and the energy maths in
 * [CaptureEnergyMathTest]. These pins fail loudly if the engine stops wiring
 * them as designed:
 *  - the probe runs only AFTER the Bluetooth capture device is applied;
 *  - it is armed only for the PBX recorder extension in a debug build;
 *  - it runs at most once per call and its log lines are posted to the main
 *    handler (the listener is main-thread);
 *  - call end drops the arm/run state and shutdown stops the executor.
 */
class CaptureProbeWiringTest {

    private val engineSource: String = listOf(
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
    ).first { it.exists() }.readText()

    private fun body(start: String, end: String): String {
        val from = engineSource.indexOf(start)
        assertTrue("missing declaration: $start", from >= 0)
        val to = engineSource.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end", to > from)
        return engineSource.substring(from, to)
    }

    private val applyAudioRoute: String by lazy {
        body(
            "private fun applyAudioRoute(key: String?, route: AudioRoute, mayRetry: Boolean) {",
            "\n    /** True when Android's communication device is a Bluetooth SCO/BLE headset. */"
        )
    }

    private val probeFn: String by lazy {
        body(
            "private fun maybeRunCaptureProbe(key: String?, route: AudioRoute) {",
            "\n    /**\n     * #831 D1: re-establish the SCO communication device"
        )
    }

    private val makeCall: String by lazy {
        body("override fun makeCall(", "\n    private fun Call.State.isTerminal()")
    }

    private val finishCall: String by lazy {
        body("private fun finishCall(key: String, reason: String) {", "\n    private fun ")
    }

    private val shutdown: String by lazy {
        body("override fun shutdown(): Boolean {", "\n    private fun addAccount(")
    }

    @Test
    fun probe_runsAfterTheCaptureDeviceIsApplied() {
        val inputApply = applyAudioRoute.indexOf("call.inputAudioDevice = input")
        val probe = applyAudioRoute.indexOf("maybeRunCaptureProbe(key, route)")
        assertTrue("capture device apply missing", inputApply >= 0)
        assertTrue("probe call missing", probe >= 0)
        assertTrue("probe must follow the capture apply", inputApply < probe)
    }

    @Test
    fun probe_isGatedByThePolicyAndRunsOncePerCall() {
        assertTrue(
            "probe must be gated by CaptureProbePolicy.shouldProbe",
            probeFn.contains("CaptureProbePolicy.shouldProbe(")
        )
        assertTrue(
            "probe must be one-shot per call",
            probeFn.contains("captureProbeRanKeys.add(key)")
        )
        assertTrue(
            "probe must log through the main handler, not the worker thread",
            probeFn.contains("mainHandler.post { log(line) }")
        )
        assertTrue(
            "probe must settle before reading so it does not race the SDK capture open",
            probeFn.contains("mainHandler.postDelayed(") &&
                probeFn.contains("CAPTURE_PROBE_SETTLE_MS")
        )
        assertTrue(
            "probe must only read once media is running",
            probeFn.contains("Call.State.StreamsRunning")
        )
        assertTrue(
            "probe must read energy through CaptureEnergyProbe",
            probeFn.contains("CaptureEnergyProbe")
        )
        assertTrue(
            "probe must log the SDK mic/AEC/gain state once",
            probeFn.contains("capture_probe sdk mic_enabled=")
        )
    }

    @Test
    fun arming_isDebugOnlyAndForTheRecorderExtension() {
        val arm = makeCall.indexOf("captureProbeArmedKeys.add(key)")
        assertTrue("arming missing", arm >= 0)
        val guard = makeCall.lastIndexOf("debugBuild", arm)
        assertTrue("arming must be debug-gated", guard >= 0 && guard < arm)
        val ext = makeCall.lastIndexOf("CaptureProbePolicy.RECORDER_EXTENSION", arm)
        assertTrue("arming must be keyed to the recorder extension", ext >= 0 && ext < arm)
    }

    @Test
    fun callEndAndShutdown_releaseTheProbe() {
        assertTrue(finishCall.contains("captureProbeArmedKeys.remove(key)"))
        assertTrue(finishCall.contains("captureProbeRanKeys.remove(key)"))
        assertTrue(shutdown.contains("captureProbeExecutor?.shutdownNow()"))
        assertTrue(
            "the probe executor is created only inside the gated probe function",
            probeFn.contains("Executors.newSingleThreadExecutor()") &&
                engineSource.split("Executors.newSingleThreadExecutor()").size == 2
        )
    }
}
