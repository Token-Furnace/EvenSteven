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

    private val holdStateSrc: String = listOf(
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/PlaybackHoldState.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/PlaybackHoldState.kt"),
        File("src/engineFull/java/org/evensteven/phone/sip/PlaybackHoldState.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/PlaybackHoldState.kt")
    ).first { it.exists() }.readText()

    @Test
    fun holdSilencesPlaybackOnlyNeverTheMic() {
        assertTrue(holdFn.contains("playbackHold.arm(key)"))
        assertFalse("hold must not touch the mic", holdFn.contains("setMicEnabled"))
        assertTrue(engine.contains("PlaybackHoldState("))
        assertTrue(engine.contains("core.setPlaybackGainDb(db)"))
        assertTrue(engine.contains("core.getPlaybackGainDb()"))
        // The -80 dB silence itself lives in the extracted state class,
        // whose semantics run in PlaybackHoldStateTest (host, fake gain).
        assertTrue(holdStateSrc.contains("setGainDb(-80f)"))
    }

    @Test
    fun makeCallAssertsLinkAndArmsHoldBeforeInvite() {
        assertBefore(makeCallFn, "preselectCommDeviceForDial()", "invite.start(", "dial assert before INVITE")
        assertBefore(makeCallFn, "holdLocalPlayback(key)", "invite.start(", "hold armed before INVITE")
        assertTrue(makeCallFn.contains("shouldHoldPlaybackAtCallStart("))
        assertTrue(makeCallFn.contains("emergencyCall = emergencyDialing"))
        assertTrue(makeCallFn.contains("releaseLocalPlayback(key, \"invite failed\")"))
        assertTrue(makeCallFn.contains("releaseLocalPlayback(key, \"invite exception\")"))
        assertBefore(makeCallFn, "schedulePlaybackHoldGate(key, call)", "preselectBluetoothDevices(key, call)", "gate scheduled before preselect")
    }

    @Test
    fun gatePollsConnectedSignalLimitAndLostHeadset() {
        assertTrue(gateFn.contains("bluetoothAudioConnectedNow()"))
        assertTrue(gateFn.contains("shouldReleasePlaybackHold("))
        assertTrue(gateFn.contains("outputIsBluetooth(call)"))
        assertTrue(gateFn.contains("commDeviceIsBleHeadset = commDeviceIsBleHeadset()"))
        assertTrue(gateFn.contains("commDeviceIsBluetooth = bluetoothCommDeviceActive()"))
        assertTrue(gateFn.contains("routedSinceMs"))
        assertTrue(gateFn.contains("routedForMs = routedForMs"))
        assertTrue(gateFn.contains("releaseLocalPlayback(key, \"headset connected and routed\")"))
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

        val resetFn = body(engine, "private fun resetMicForNewCall(key: String) {", "override fun setMute(muted: Boolean) {")
        assertTrue(resetFn.contains("internalMuteReset = true"))

        val setMuteFn = body(engine, "override fun setMute(muted: Boolean) {", "tapBridge?.setNearMuted(muted)")
        assertTrue(setMuteFn.contains("!internalMuteReset"))
        assertTrue(setMuteFn.contains("releaseAllPlaybackHolds(\"unmute\")"))
        assertBefore(setMuteFn, "releaseAllPlaybackHolds(\"unmute\")", "core.setMicEnabled(!muted)", "unmute release precedes mic apply")

        val finishFn = body(engine, "private fun finishCall(key: String, reason: String) {", "private fun keyOf(call: Call)")
        assertTrue(finishFn.contains("releaseLocalPlayback(key, \"call ended\")"))
    }

    @Test
    fun pre31ProxyInFlightCountsAsPossiblyWanted() {
        // ccpump DEFECTS-1 on 2216aaf7c6: pre-API31 the BluetoothHeadset
        // proxy is async; null-on-first-use must not read as "no headset".
        val scoFn = body(
            engine,
            "private fun scoDeviceAvailableForHold(): Boolean",
            "private fun bluetoothHeadsetProxyOrNull()"
        )
        assertTrue(scoFn.contains("bluetoothHeadsetProxyRequestInFlight()"))
        val inFlightFn = body(
            engine,
            "private fun bluetoothHeadsetProxyRequestInFlight(): Boolean",
            "private fun bluetoothHeadsetProxyOrNull()"
        )
        assertTrue(inFlightFn.contains("bluetoothHeadsetProxy == null && bluetoothHeadsetProxyRequested"))
    }

    @Test
    fun confirmedRouteReportReleasesHoldEventDriven() {
        val publishFn = body(
            engine,
            "private fun publishAudioRouteReport(",
            "private fun finishCall(key: String, reason: String) {"
        )
        assertTrue(publishFn.contains("honest.playback == AudioRoute.BLUETOOTH"))
        assertTrue(publishFn.contains("honest.capture == AudioRoute.BLUETOOTH"))
        assertTrue(publishFn.contains("releaseLocalPlayback(callKey, \"route confirmed\")"))
        // Checker V2: event release must also require the headset audio
        // link (or BLE comm device), never CONFIRMED shape alone —
        // a preselect-time publish can be CONFIRMED while SCO connects.
        assertTrue(publishFn.contains("bluetoothAudioConnectedNow() || commDeviceIsBleHeadset()"))
        assertBefore(
            publishFn,
            "releaseLocalPlayback(callKey, \"route confirmed\")",
            "listener.onAudioRouteReported",
            "hold released at confirmed report, before publish"
        )
    }

    @Test
    fun preselectBailIsLogged() {
        val preselectFn = body(engine, "private fun preselectBluetoothDevices(key: String, call: Call) {", "private fun applyAudioRoute(")
        assertTrue(preselectFn.contains("bluetooth preselect skipped: no BT output listed"))
    }
}
