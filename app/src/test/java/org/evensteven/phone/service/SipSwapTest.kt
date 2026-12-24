package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.service.CrossTransportHoldTracker.Action
import org.evensteven.phone.service.CrossTransportHoldTracker.ActionKind
import org.evensteven.phone.service.CrossTransportHoldTracker.Kind
import org.evensteven.phone.service.UnifiedCallActionPlanner.SipSwap
import org.evensteven.phone.service.UnifiedCallActionPlanner.SipSwapPolicy
import org.evensteven.phone.telecom.TelecomMuteChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1056: Swap and Resume with two SIP calls. */
class SipSwapTest {

    private var now = 1_000L
    private val tracker = CrossTransportHoldTracker { now }

    private fun call(
        id: String,
        hold: LocalHoldState = LocalHoldState.IDLE,
        phase: CallPhase = if (hold == LocalHoldState.HELD) CallPhase.ON_HOLD else CallPhase.ACTIVE,
        remoteHold: Boolean = false,
        engineCanHold: Boolean = true,
        isConference: Boolean = false,
    ) = UnifiedCallInfo(
        callId = id,
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "Lab",
        remoteNumber = "600",
        remoteName = "600",
        isIncoming = false,
        phase = phase,
        localHold = hold,
        remoteHold = remoteHold,
        engineCanHold = engineCanHold,
        isConference = isConference,
    )

    private val held = LocalHoldState.HELD

    @Test
    fun `swap holds the talking call and resumes the held one, whichever is in front`() {
        assertEquals(SipSwap("a", "b"), SipSwapPolicy.plan(call("a"), call("b", held)))
        assertEquals(SipSwap("b", "a"), SipSwapPolicy.plan(call("a", held), call("b")))
    }

    @Test
    fun `swap with both calls held resumes the one behind`() {
        assertEquals(SipSwap(null, "b"), SipSwapPolicy.plan(call("a", held), call("b", held)))
    }

    @Test
    fun `swap never leaves two calls talking`() {
        // The talking call cannot be held: no engine support, or held by the far end.
        assertNull(SipSwapPolicy.plan(call("a", engineCanHold = false), call("b", held)))
        assertNull(SipSwapPolicy.plan(call("a", phase = CallPhase.ON_HOLD, remoteHold = true), call("b", held)))
        assertNull(SipSwapPolicy.plan(call("a", LocalHoldState.UNCERTAIN), call("b", held)))
        assertNull(SipSwapPolicy.plan(call("a"), call("b")))
    }

    @Test
    fun `swap waits for a pending request and leaves unestablished calls and conferences alone`() {
        for (pending in listOf(LocalHoldState.PENDING_HOLD, LocalHoldState.PENDING_RESUME)) {
            assertNull(SipSwapPolicy.plan(call("a", pending), call("b", held)))
            assertNull(SipSwapPolicy.plan(call("a", held), call("b", pending)))
        }
        for (phase in listOf(CallPhase.CONNECTING, CallPhase.DIALING, CallPhase.RINGING, CallPhase.INCOMING)) {
            assertNull(SipSwapPolicy.plan(call("a", held), call("b", phase = phase)))
        }
        assertNull(SipSwapPolicy.plan(call("a", isConference = true), call("b", held)))
    }

    @Test
    fun `resume alone only beside a call that is really on hold`() {
        assertTrue(SipSwapPolicy.mayResumeBeside(null))
        assertTrue(SipSwapPolicy.mayResumeBeside(call("b", held)))
        assertTrue(SipSwapPolicy.mayResumeBeside(call("b", phase = CallPhase.ON_HOLD, remoteHold = true)))
        assertTrue(SipSwapPolicy.mayResumeBeside(call("b", isConference = true)))
        assertFalse(SipSwapPolicy.mayResumeBeside(call("b")))
        // The hold was sent but never confirmed: that call may still be sending.
        assertFalse(SipSwapPolicy.mayResumeBeside(call("b", LocalHoldState.UNCERTAIN, CallPhase.ON_HOLD)))
        assertFalse(SipSwapPolicy.mayResumeBeside(call("b", LocalHoldState.PENDING_HOLD)))
        assertFalse(SipSwapPolicy.mayResumeBeside(call("b", LocalHoldState.PENDING_RESUME)))
        assertFalse(SipSwapPolicy.mayResumeBeside(call("b", phase = CallPhase.CONNECTING)))
    }

    @Test
    fun `an unconfirmed hold or resume still lets the user reach and end either call`() {
        val uncertain = call("b", LocalHoldState.UNCERTAIN, CallPhase.ON_HOLD)
        assertNull(SipSwapPolicy.plan(call("a", held), uncertain))
        assertTrue(SipSwapPolicy.switchesFrontOnly(call("a", held), uncertain))
        assertTrue(SipSwapPolicy.switchesFrontOnly(uncertain, call("a", held)))
        assertFalse(SipSwapPolicy.switchesFrontOnly(call("a", held), call("b", held)))
        assertFalse(SipSwapPolicy.switchesFrontOnly(call("a"), uncertain))
        assertFalse(SipSwapPolicy.switchesFrontOnly(call("a", LocalHoldState.PENDING_HOLD), uncertain))
    }

    @Test
    fun `Telecom repeating not muted does not undo the mute, a headset mute still counts`() {
        val telecom = TelecomMuteChange()
        assertFalse(telecom.changed(false))
        assertFalse(telecom.changed(false))
        assertTrue(telecom.changed(true))
        assertFalse(telecom.changed(true))
        assertTrue(telecom.changed(false))
    }

    private fun registerSwap() = tracker.register(
        kind = Kind.SIP_HOLD_THEN_SIP_RESUME,
        sipCallId = "a",
        cellularCallId = null,
        secondarySipCallId = "b"
    )

    @Test
    fun `the other call is resumed once, only after the hold is confirmed`() {
        val token = registerSwap()
        assertEquals(token, registerSwap()) // double tap
        assertEquals(emptyList<Action>(), tracker.onSipHoldConfirmed("b", true))
        assertEquals(emptyList<Action>(), tracker.onCellularSnapshot(null, null))
        assertEquals(
            listOf(Action(ActionKind.RESUME_OTHER_SIP, sipCallId = "a", secondarySipCallId = "b")),
            tracker.onSipHoldConfirmed("a", true)
        )
        assertEquals(emptyList<Action>(), tracker.onSipHoldConfirmed("a", true))
    }

    @Test
    fun `no resume when the hold is taken back, expires, or the call ends`() {
        registerSwap()
        assertEquals(emptyList<Action>(), tracker.onSipHoldConfirmed("a", false))
        assertEquals(emptyList<Action>(), tracker.onSipHoldConfirmed("a", true))

        registerSwap()
        assertEquals(emptyList<Action>(), tracker.onSipHoldExpired("a"))
        assertEquals(emptyList<Action>(), tracker.onSipHoldConfirmed("a", true))

        val token = registerSwap()
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS
        assertEquals(emptyList<Action>(), tracker.expireIfTimedOut(token, now))
        assertEquals(emptyList<Action>(), tracker.onSipHoldConfirmed("a", true))

        registerSwap()
        tracker.onSipCallEnded("a")
        assertEquals(emptyList<Action>(), tracker.onSipHoldConfirmed("a", true))
    }

    @Test
    fun `a SIM call during a swap stops the resume and nothing else`() {
        registerSwap()
        val dial = tracker.register(Kind.SIP_HOLD_FOR_CELLULAR_DIAL, sipCallId = "a", cellularCallId = null)
        tracker.cancelSipSwaps()
        assertTrue(tracker.isPending(dial))
        assertEquals(emptyList<Action>(), tracker.onSipHoldConfirmed("a", true))
    }

    @Test
    fun `a SIM call also pauses the call that a swap is just resuming`() {
        val resuming = call("b", LocalHoldState.PENDING_RESUME, CallPhase.ON_HOLD)
        assertTrue(
            UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(
                resuming.phase, resuming.isOnHold, resumePending = true
            )
        )
        assertFalse(UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(CallPhase.ON_HOLD, true))
    }

    /** The coordinator needs an Android runtime: see [CrossTransportCoordinatorOrderingTest]. */
    @Test
    fun `the coordinator uses the plan for Swap and Resume and arms the resume before the hold`() {
        val source = listOf(
            File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
            File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        ).first { it.exists() }.readText()
        fun body(start: String, end: String) = source.substringAfter(start, "").substringBefore(end)

        assertTrue(body("fun swapCalls()", "\n    }\n").contains("SwapAction.SIP_SWAP -> swapSipCalls()"))
        val hold = body("fun toggleHold()", "\n    }\n")
        val swapFirst = hold.indexOf("swapSipCalls(resumeOnly = primary.callId)")
        val refuse = hold.indexOf("SipSwapPolicy.mayResumeBeside(other)")
        assertTrue(swapFirst >= 0 && swapFirst < refuse && refuse < hold.indexOf("setSipHold(primary.callId, target)"))
        assertTrue(body("private fun pauseActiveSipCallIfAny()", "\n    }\n").contains("cancelSipSwaps()"))
        assertTrue(body("is RouteDecision.PlaceEmergencyCellular -> {", "placeCall(").contains("cancelSipSwaps()"))

        val swap = body("private fun swapSipCalls(", "\n    }\n")
        val armed = swap.indexOf("Kind.SIP_HOLD_THEN_SIP_RESUME")
        assertTrue(armed >= 0 && armed < swap.indexOf("setSipHold(plan.holdCallId, true)"))

        val resume = body("private fun resumeSwappedSipCall(", "\n    }\n")
        val front = resume.indexOf("bringSipCallToFront(callId)")
        assertTrue(front >= 0 && front < resume.indexOf("setSipHold(callId, false)"))

        // The microphone mute is one for all calls: both ways to the front carry it along.
        assertTrue(body("private fun bringSipCallToFront(", "\n    }\n").contains("next.copy(isMuted = front.isMuted)"))
        assertTrue(source.contains("_sipSecondaryLeg.value?.copy(isMuted = info.isMuted)"))
    }
}
