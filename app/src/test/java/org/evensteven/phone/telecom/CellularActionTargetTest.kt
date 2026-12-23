package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.ui.seam.notificationTarget
import org.evensteven.phone.service.sipActionUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CellularActionTargetTest {
    private data class FakeCall(val id: String, var phase: CallPhase)
    private val a = FakeCall("cell_a", CallPhase.INCOMING)
    private val b = FakeCall("cell_b", CallPhase.ACTIVE)
    private val calls = mutableListOf(a, b)

    private val effects = mutableListOf<Pair<FakeCall, CellularAction>>()

    private val cues = mutableListOf<String>()

    private fun dispatch(
        id: String?,
        action: CellularAction,
        fails: Boolean = false,
        phase: (FakeCall) -> CallPhase = FakeCall::phase,
    ) {
        dispatchCellularAction(
            calls, id, action, { b }, FakeCall::id, phase,
            stopGlyph = { cues += "glyph" },
            stopRingback = { cues += "ringback" },
        ) { call, op ->
            if (fails) error("Telecom rejected operation")
            effects += call to op
        }
    }

    @Test fun retiredIdNeverTouchesNewPrimaryOrSharedAudio() {
        calls.remove(a)
        for (phase in listOf(CallPhase.ACTIVE, CallPhase.INCOMING)) {
            b.phase = phase
            CellularAction.entries.forEach { dispatch(a.id, it) }
        }
        assertEquals(0, effects.size)
        assertEquals(0, cues.size)
    }

    @Test fun waitingCallCanBeAnsweredOrDeclinedOnlyUntilItBecomesActive() {
        dispatch(a.id, CellularAction.ANSWER)
        dispatch(a.id, CellularAction.DECLINE)
        a.phase = CallPhase.ACTIVE
        dispatch(a.id, CellularAction.ANSWER)
        dispatch(a.id, CellularAction.DECLINE)
        dispatch(a.id, CellularAction.HANGUP)
        assertEquals(listOf(a to CellularAction.ANSWER, a to CellularAction.DECLINE, a to CellularAction.HANGUP), effects)
    }

    @Test fun disappearingOrAmbiguousCallsAreNeverTargets() {
        for (phase in listOf(CallPhase.DISCONNECTING, CallPhase.ENDED)) {
            a.phase = phase
            CellularAction.entries.forEach { dispatch(a.id, it) }
        }
        a.phase = CallPhase.INCOMING
        calls.add(a.copy())
        CellularAction.entries.forEach { dispatch(a.id, it) }
        assertEquals(0, effects.size)
        assertEquals(0, cues.size)
    }

    @Test fun onlyNullRequestsTheCurrentCall() {
        dispatch(null, CellularAction.HANGUP)
        dispatch(null, CellularAction.ANSWER)
        b.phase = CallPhase.INCOMING
        dispatch(null, CellularAction.ANSWER)
        dispatch("", CellularAction.HANGUP)
        dispatch(" ", CellularAction.ANSWER)
        assertEquals(listOf(b to CellularAction.HANGUP, b to CellularAction.ANSWER), effects)
    }

    @Test fun phaseChangesAndFailedTelecomCallsLeaveCuesAlone() {
        for (action in CellularAction.entries) {
            var reads = 0
            dispatch(a.id, action) { if (++reads == 1) CallPhase.INCOMING else CallPhase.ACTIVE }
            dispatch(a.id, action, fails = true)
        }
        assertEquals(0, effects.size)
        assertEquals(0, cues.size)
    }

    @Test fun hangingUpWhileRingingRejectsAndAnswerOnlyStopsGlyph() {
        dispatch(a.id, CellularAction.ANSWER)
        assertEquals(listOf("glyph"), cues)
        dispatch(a.id, CellularAction.HANGUP)
        assertEquals(listOf("glyph", "glyph", "ringback"), cues)
        assertEquals(a to CellularAction.DECLINE, effects.last())
    }

    @Test fun thirdCallMayBeHungUpButCannotBeAnsweredWhenNotRinging() {
        val third = FakeCall("cell_c", CallPhase.ON_HOLD)
        calls += third
        for (phase in listOf(CallPhase.DIALING, CallPhase.CONNECTING, CallPhase.ON_HOLD)) {
            third.phase = phase
            CellularAction.entries.forEach { dispatch(third.id, it) }
        }
        assertEquals(List(3) { third to CellularAction.HANGUP }, effects)
    }

    @Test fun actionIdentityChangesWithCallEvenWhenRequestCodeIsReused() {
        val first = cellularActionUri(a.id)
        val second = cellularActionUri(b.id)
        assertNotEquals(first, second)
        assertEquals(a.id, notificationTarget(a.id, "CELLULAR", first)?.id)
        assertNull(notificationTarget(a.id, "CELLULAR", second))
        assertNull(notificationTarget(b.id, "CELLULAR", first))
    }

    @Test fun malformedExtrasCannotBecomeCurrentCallControls() {
        val uri = cellularActionUri(a.id)
        assertNull(notificationTarget(null, "CELLULAR", uri))
        assertNull(notificationTarget(" ", "CELLULAR", uri))
        assertNull(notificationTarget(a.id, null, uri))
        assertNull(notificationTarget(a.id, "unknown", uri))
        assertNull(notificationTarget(a.id, "CELLULAR", null))
        assertNull(notificationTarget(a.id, "SIP", uri))
        assertNull(notificationTarget("sip-a", "SIP", null))
        assertEquals(CallTransportType.SIP, notificationTarget("sip-a", "SIP", sipActionUri("sip-a"))?.transport)
    }

    @Test fun staleSipActionsWithoutTheirPerCallUriAreRejected() {
        val first = sipActionUri("sip-a")
        val second = sipActionUri("sip-b")
        assertNotEquals(first, second)
        assertEquals("sip-a", notificationTarget("sip-a", "SIP", first)?.id)
        // A stale notification for another call, a missing URI (the old SIP
        // shape), and a cellular URI must never become a SIP control.
        assertNull(notificationTarget("sip-a", "SIP", second))
        assertNull(notificationTarget("sip-b", "SIP", first))
        assertNull(notificationTarget("sip-a", "SIP", null))
        assertNull(notificationTarget("sip-a", "SIP", cellularActionUri("sip-a")))
        assertNull(notificationTarget(null, "SIP", first))
        assertNull(notificationTarget(" ", "SIP", sipActionUri(" ")))
    }
}
