package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic host-side tests for issue #57 SIP hold/resume confirmation paths.
 * These test the PendingHoldRequests tracker and SipCallTransitions purely at the
 * Kotlin level — no Android runtime required. Time is advanced via the `now`
 * variable matching the pattern in PendingHoldRequestsTest.
 *
 * Level: orchestrator/transition (pure Kotlin, no Android dependencies).
 * Residual R2 from the #57 close-audit (701-solar): reject -> baseline restored;
 * accept-without-confirmation -> UNCERTAIN expiry keeping last issued direction;
 * late confirmation after call end -> dropped.
 */
class SipHoldConfirmationTests {

    private var now = 1_000L
    private val requests = PendingHoldRequests { now }
    private val baseline = HoldBaseline(
        localHold = false,
        remoteHold = false,
        phase = CallPhase.ACTIVE
    )

    private fun beginHold(
        callId: String = "call-1",
        hold: Boolean = true
    ): HoldIssue = requests.begin(callId, hold, baseline)

    private fun advance(ms: Long) {
        now += ms
    }

    /**
     * Test 1: engine rejects pause/resume -> Expired with the baseline preserved
     * (lastIssued null = restore baseline), pending removed, later signal dropped.
     */
    @Test
    fun engineRejectsHold_RestoresBaselineAndDropsSignal() {
        val issue = beginHold(hold = true)
        val outcome = requests.onEngineResult(issue, /*accepted=*/ false)

        assertTrue("Expected Expired outcome, got $outcome", outcome is HoldOutcome.Expired)
        val expiry = (outcome as HoldOutcome.Expired).expiry
        assertEquals("Baseline should be unchanged when engine rejects", baseline, expiry.baseline)
        assertNull("lastIssued should be null when engine never accepted", expiry.lastIssued)
        assertNull("Pending request should be removed after expiry", requests.pendingFor("call-1"))

        assertEquals(
            HoldSignalResult.Dropped,
            requests.onLocalSignal("call-1", true)
        )
    }

    /**
     * Test 2: engine accepts but never confirms -> after CONFIRM_TIMEOUT_MS the
     * request expires UNCERTAIN (lastIssued=true kept, baseline unchanged); the
     * first matching late signal confirms via tombstone exactly once; a repeat
     * is dropped (no duplicate action).
     */
    @Test
    fun engineAcceptsButNeverConfirms_UncertainAfterTimeout() {
        val issue = beginHold(hold = true)
        val engineResult = requests.onEngineResult(issue, /*accepted=*/ true)
        assertEquals("Engine should accept the hold request", HoldOutcome.Accepted, engineResult)

        val pending = requests.pendingFor("call-1")
        assertNotNull(pending)
        assertEquals(true, pending!!.lastIssued)
        assertEquals(false, pending.inFlight)

        advance(PendingHoldRequests.CONFIRM_TIMEOUT_MS)
        val expiry = requests.expireIfTimedOut("call-1", issue.token, now)
        assertNotNull("request must expire once the confirm timeout elapses", expiry)
        assertEquals(true, expiry!!.lastIssued)
        assertEquals(baseline, expiry.baseline)
        assertNull(requests.pendingFor("call-1"))

        assertEquals(
            HoldSignalResult.Confirmed("call-1", true, late = true),
            requests.onLocalSignal("call-1", true)
        )
        assertEquals(
            HoldSignalResult.Dropped,
            requests.onLocalSignal("call-1", true)
        )
    }

    /**
     * Test 3: late confirmation after call ended -> confirmedLocalHold returns
     * null (ended-phase guard), no state change published. Positive control:
     * the same call ACTIVE confirms normally, so the guard is what drops it.
     */
    @Test
    fun lateConfirmationAfterCallEnded_DroppedNoStateChange() {
        val endedCall = UnifiedCallInfo(
            callId = "call-1", transportType = CallTransportType.SIP, lineId = null,
            lineLabel = "Test", remoteNumber = "", remoteName = "", isIncoming = false,
            phase = CallPhase.ENDED,
        )
        val result = SipCallTransitions.confirmedLocalHold(endedCall, "call-1", true)
        assertNull("confirmedLocalHold must return null for an ENDED call", result)

        val activeCall = endedCall.copy(phase = CallPhase.ACTIVE)
        val confirmed = SipCallTransitions.confirmedLocalHold(activeCall, "call-1", true)
        assertNotNull("positive control: ACTIVE call must confirm", confirmed)
        assertEquals(LocalHoldState.HELD, confirmed!!.localHold)
        assertEquals(CallPhase.ON_HOLD, confirmed.phase)
    }
}
