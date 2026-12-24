package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 outgoing earpiece-leak wiring pins (source-order style of
 * BluetoothPreselectWiringTest).
 *
 * Defect (S20, be5a48ecd): on outgoing calls with a headset connected,
 * the SDK opened the voice path on the handset 200-294 ms after the
 * INVITE while far-end sound was already arriving, for 0.21-0.49 s
 * (7/10 calls). Fix: arm a playback-only hold (gain -80 dB; mic/mute
 * untouched) before the INVITE when a headset is wanted and its audio
 * link is not yet CONNECTED, ask for the link before the INVITE, and
 * release on headset-audio-connected / limit / route tap / unmute /
 * call end / lost headset. Release signal is the headset profile's
 * isAudioConnected, never the app's comm-device "matched" line.
 * These pins fail if any arm/release/order is removed. Device proof
 * is earstart831.sh 10/10 on S20 + S25 (owner-run) — see PR body.
 */
class BluetoothPlaybackHoldWiringTest {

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

    private val makeCallFn: String by lazy {
        body(engine, "override fun makeCall(", "private fun Call.State.isTerminal()")
    }

    private val holdFn: String by lazy {
        body(engine, "private fun holdLocalPlayback(key: String) {", "private fun releaseLocalPlayback(")
    }

    private val gateFn: String by lazy {
        body(engine, "private fun schedulePlaybackHoldGate(key: String, call: Call) {", "private fun preselectBluetoothDevices(")
    }

    private val audioConnectedFn: String by lazy {
        body(engine, "private fun bluetoothAudioConnectedNow(): Boolean", "private fun bluetoothHeadsetProfileConnected()")
    }

    @Test
    fun holdSilencesPlaybackOnlyNeverTheMic() {
        assertTrue(holdFn.contains("core.setPlaybackGainDb(-80f)"))
        assertFalse("hold must not touch the mic", holdFn.contains("setMicEnabled"))
        assertTrue(holdFn.contains("core.getPlaybackGainDb()"))
    }

    @Test
    fun makeCallAssertsLinkAndArmsHoldBeforeInvite() {
        assertBefore(makeCallFn, "preselectCommDeviceForDial()", "val call = invite.start(", "dial assert before INVITE")
        assertBefore(makeCallFn, "holdLocalPlayback(key)", "val call = invite.start(", "hold armed before INVITE")
        assertTrue(makeCallFn.contains("shouldHoldPlaybackAtCallStart("))
        assertTrue(makeCallFn.contains("emergencyCall = emergencyDialing"))
        assertTrue(makeCallFn.contains("releaseLocalPlayback(key, \"invite failed\")"))
    }

    @Test
    fun gatePollsConnectedSignalLimitAndLostHeadset() {
        assertTrue(gateFn.contains("bluetoothAudioConnectedNow()"))
        assertTrue(gateFn.contains("playbackHoldExpired(elapsedMs)"))
        assertTrue(gateFn.contains("releaseLocalPlayback(key, \"limit\")"))
        assertTrue(gateFn.contains("releaseLocalPlayback(key, \"headset lost\")"))
        assertTrue(gateFn.contains("!scoDeviceAvailableForHold()"))
        assertTrue(gateFn.contains("releaseLocalPlayback(key, \"call ended\")"))
        assertTrue(gateFn.contains("PLAYBACK_HOLD_POLL_MS"))
    }

    @Test
    fun releaseSignalIsHeadsetProfileAudioNotMatchedLine() {
        assertTrue(audioConnectedFn.contains("proxy.isAudioConnected(device)"))
        assertFalse("release must not use the comm-device matched line", audioConnectedFn.contains("commDeviceMatchesRoute"))
        assertFalse("release must not use device listings", audioConnectedFn.contains("am.availableCommunicationDevices"))
    }

    @Test
    fun routeTapUnmuteAndCallEndReleaseAtOnce() {
        val applyFn = body(engine, "private fun applyAudioRoute(key: String?, route: AudioRoute, mayRetry: Boolean) {", "    private fun ")
        assertTrue(applyFn.contains("releaseLocalPlayback(heldKey, \"route tap\")"))

        val moveFn = body(engine, "override fun movePlayerOffBluetooth(", "private fun preselectBluetoothDevices(")
        assertTrue(moveFn.contains("releaseLocalPlayback(key, \"route tap\")"))
        assertBefore(applyFn, "route != AudioRoute.BLUETOOTH", "releaseLocalPlayback(heldKey, \"route tap\")", "tap release gated on non-BT route")

        val setMuteFn = body(engine, "override fun setMute(muted: Boolean) {", "tapBridge?.setNearMuted(muted)")
        assertTrue(setMuteFn.contains("releaseAllPlaybackHolds(\"unmute\")"))
        assertBefore(setMuteFn, "releaseAllPlaybackHolds(\"unmute\")", "core.setMicEnabled(!muted)", "unmute release precedes mic apply")

        val finishFn = body(engine, "private fun finishCall(key: String, reason: String) {", "private fun keyOf(call: Call)")
        assertTrue(finishFn.contains("releaseLocalPlayback(key, \"call ended\")"))
    }

    @Test
    fun incomingAnswerArmsHoldBeforeAcceptAfterSamplingBeforePreselect() {
        val answerFn = body(
            engine,
            "override fun answer(key: String, withVideo: Boolean) {",
            "// ---------------------------------------------------------------- Video & Encryption Controls"
        )
        assertBefore(answerFn, "val btWantedAtAnswer", "preselectBluetoothDevices(key, call)", "incoming wanted sampled before preselect")
        assertBefore(answerFn, "holdLocalPlayback(key)", "call.acceptWithParams(params)", "incoming hold armed before accept")
        assertTrue(answerFn.contains("releaseLocalPlayback(key, \"answer failed\")"))
        assertBefore(answerFn, "holdLocalPlayback(key)", "schedulePlaybackHoldGate(key, call)", "incoming gate scheduled with the arm")
    }

    @Test
    fun preselectBailIsLogged() {
        val preselectFn = body(engine, "private fun preselectBluetoothDevices(key: String, call: Call) {", "private fun applyAudioRoute(")
        assertTrue(preselectFn.contains("bluetooth preselect skipped: no BT output listed"))
    }
}
