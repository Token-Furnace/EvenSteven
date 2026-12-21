package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 route-echo dedupe wiring pins (source-order style of
 * AudioRouteResampleWiringTest; the coordinator has no unit-test
 * harness, so placement is pinned on the source and the decision
 * itself is unit-tested pure in SipCallTransitionsTest).
 *
 * The framework-echo path (onSipAudioRouteUpdated) must skip the
 * engine dispatch when the wanted route is already CONFIRMED and the
 * comm device agrees — BEFORE the request stamp (which would clear
 * the confirmations) and before the dispatch. The user-tap path
 * (selectSipAudioRoute) must stay undeduped: a tap is intent, and the
 * D1/D4 recovery dispatches ride the echo path's non-skip cases.
 */
class RouteEchoDedupeWiringTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val echoFn: String by lazy {
        source
            .substringAfter("fun onSipAudioRouteUpdated(current: AudioRoute, available: Set<AudioRoute>) {")
            .substringBefore("\n    /**\n     * #831 dedupe input:")
    }

    @Test
    fun echoSkipGuardPrecedesRequestStampDispatchStampAndEngineDispatch() {
        val guardAt = echoFn.indexOf(
            "SipCallTransitions.shouldSkipFrameworkRouteDispatch(liveNow, current, bluetoothCommDeviceActiveNow())"
        )
        assertTrue("echo path must consult the dedupe decision", guardAt >= 0)
        val requestStampAt = echoFn.indexOf("SipCallTransitions.audioRouteRequested(fresh, current)")
        assertTrue("request stamp missing", requestStampAt >= 0)
        assertTrue(
            "skip must precede the request stamp (which would clear confirmations)",
            guardAt < requestStampAt
        )
        val dispatchStampAt = echoFn.indexOf("audioRouteRequestedAtElapsedMs = SystemClock.elapsedRealtime()")
        assertTrue("dispatch stamp missing", dispatchStampAt >= 0)
        assertTrue(
            "skip must precede the dispatch stamp (a skipped echo is not a dispatch)",
            guardAt < dispatchStampAt
        )
        val dispatchAt = echoFn.indexOf("engine?.setAudioRoute(info.callId, current)")
        assertTrue("engine dispatch missing", dispatchAt >= 0)
        assertTrue("skip must precede the engine dispatch", guardAt < dispatchAt)
    }

    @Test
    fun echoSkipLogsOneEvenStevenSipLine() {
        assertTrue(
            "a skipped repeat must leave one EvenStevenSip log line for the device log",
            echoFn.contains("audio_route_dedupe_skip wanted=")
        )
    }

    @Test
    fun tapPathStaysUndeduped() {
        val tapFn = source
            .substringAfter("private fun selectSipAudioRoute(route: AudioRoute) {")
            .substringBefore("\n    fun sendSipDtmf")
        assertTrue("tap slice must contain the engine dispatch", tapFn.contains("setAudioRoute(info.callId, route)"))
        assertFalse(
            "user tap path must never consult the echo dedupe decision",
            tapFn.contains("shouldSkipFrameworkRouteDispatch")
        )
    }

    // #831: the player leaves the headset before Telecom and the engine release it.
    @Test
    fun leavingBluetoothMovesThePlayerBeforeTheHeadsetIsReleased() {
        val tapFn = source
            .substringAfter("private fun selectSipAudioRoute(route: AudioRoute) {")
            .substringBefore("\n    fun sendSipDtmf")
        val move = tapFn.indexOf("engine?.movePlayerOffBluetooth(callId, route)")
        val wait = tapFn.indexOf("delay(BluetoothAudioRoutePolicy.PLAYER_MOVE_WAIT_MS)")
        val telecom = tapFn.indexOf("switchAudioRoute(route)")
        val engine = tapFn.indexOf("setAudioRoute(info.callId, route)")
        assertTrue("move, wait, Telecom, engine", move in 0 until wait && wait < telecom && telecom < engine)
    }
}
