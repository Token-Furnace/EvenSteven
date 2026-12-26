package org.evensteven.phone.ui.incall

import java.io.File
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.service.UnifiedCallComposer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #840: an outgoing VIDEO call must keep the in-call UI alive with the primary
 * call retained and the End-call affordance reachable for the whole call -
 * dial video-first, the SIP leg progresses (ringing, connected, video on),
 * the composed state must never drop the primary call over the live leg and
 * the in-call surface must not tear itself down over a transient empty state.
 *
 * Host-side JVM pins (precedent: InCallLandscapeOnHoldTest /
 * CrossTransportCoordinatorOrderingTest): the UI needs an Android runtime and
 * this module ships JUnit for host tests only. Pure replay pins the composed
 * sequence; source/wiring pins prove the finish guard and the connect-slot
 * recovery the sequence depends on.
 */
class InCallOutgoingVideoUiAliveTest {

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
    ).first { it.exists() }.readText()

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun videoOutgoing(phase: CallPhase, remoteVideo: Boolean = false) = UnifiedCallInfo(
        callId = "video-out-840",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "Lab",
        remoteNumber = "5550100",
        remoteName = "Lab",
        isIncoming = false,
        phase = phase,
        isVideoCall = true,
        localVideoEnabled = true,
        remoteVideoEnabled = remoteVideo
    )

    // ------------------------------------------------- pure replay of the sequence

    @Test
    fun outgoingVideoSequence_retainsPrimaryCallAtEveryPhase() {
        for (phase in listOf(
                CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING, CallPhase.ACTIVE
            )) {
            val sip = videoOutgoing(phase, remoteVideo = phase == CallPhase.ACTIVE)
            val state = UnifiedCallComposer.compose(
                cellPrimary = null,
                cellSecondary = null,
                sipCall = sip
            )
            assertNotNull("primaryCall must survive phase $phase", state.primaryCall)
            assertEquals(
                "phase $phase must keep the outgoing video leg primary",
                sip.callId, state.primaryCall?.callId
            )
        }
    }

    @Test
    fun outgoingVideoSequence_endCallAffordanceStaysComposed() {
        // The End-call node (incall_hangup_button) must stay composed whenever a
        // primary call exists: it sits outside every controlsShown gate and
        // outside the INCOMING answer/decline branch.
        val deck = screen.substringAfter("BOTTOM CONTROLS")
        val hangupAt = deck.indexOf(".testTag(\"incall_hangup_button\")")
        assertTrue("hangup node must exist in the control deck", hangupAt >= 0)
        assertTrue(
            "hangup tap must stay wired to the coordinator hangup",
            deck.substring(maxOf(0, hangupAt - 600), hangupAt + 600).contains("onHangup()")
        )
        val incomingAt = deck.indexOf("if (call.phase == CallPhase.INCOMING) {")
        if (incomingAt >= 0 && incomingAt < hangupAt) {
            // brace-match the INCOMING branch; the hangup node must lie outside it
            var depth = 0
            var closed = -1
            for (i in incomingAt until deck.length) {
                when (deck[i]) {
                    '{' -> depth++
                    '}' -> { depth--; if (depth == 0) { closed = i; break } }
                }
            }
            assertTrue("incoming branch must close before the hangup node", closed in 0 until hangupAt)
        }
    }

    // ------------------------------------------- wiring the sequence depends on

    @Test
    fun nullPrimaryFinishGuard_waitsForLiveLegsBeforeTearingDown() {
        val guard = activity.substringAfter("LaunchedEffect(primary) {")
            .substringBefore("\n            LaunchedEffect(")
        assertTrue(
            "finish guard must consult live legs before finishing (transient empty over a live leg)",
            guard.contains("hasLiveCallLegs()")
        )
        assertTrue("guard must still finish() when nothing is live", guard.contains("finish()"))
    }

    @Test
    fun connectSinks_recoverALostSlotInsteadOfDroppingTheConnect() {
        val connected = coordinator.substringAfter("override fun onCallConnected(")
            .substringBefore("override fun onCallEnded(")
        assertTrue(
            "onCallConnected must recover a lost slot from the tracked connection",
            connected.contains("rebuildSipCallInfo(callKey)")
        )
        val videoState = coordinator.substringAfter("override fun onCallVideoStateChanged(")
            .substringBefore("override fun onSipCameraNotWorking(")
        assertTrue(
            "onCallVideoStateChanged must recover a lost slot the same way",
            videoState.contains("rebuildSipCallInfo(callKey)")
        )
        assertTrue(
            "recovery must refuse resurrecting an ended key",
            coordinator.substringAfter("private fun rebuildSipCallInfo(")
                .substringBefore("private fun ") .contains("endedSipCallKeys")
        )
    }
}
