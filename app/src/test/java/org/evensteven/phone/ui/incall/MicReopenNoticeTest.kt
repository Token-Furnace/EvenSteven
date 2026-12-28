package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1221 reopen failing-first pins (seam-level, pure decisions): a mid-call mic
 * grant must reopen capture on the RUNNING call before the notice clears
 * (Option A); a refused reopen keeps the honest persisted state (Option B).
 * RED on base (MicReopenOutcome/decision params absent) -> GREEN with the fix.
 */
class MicReopenNoticeTest {

    private fun sip(phase: CallPhase, isMuted: Boolean = false) = UnifiedCallInfo(
        callId = "c",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "Lab",
        remoteNumber = "5550100",
        remoteName = "Lab",
        isIncoming = true,
        phase = phase,
        isMuted = isMuted
    )

    // grant mid-ACTIVE-call -> reopen invoked successfully clears the notice
    @Test
    fun grantWithInvokedReopenClearsNoticeOnlyAfterReopenSuccess() {
        assertFalse(
            "invoked reopen must clear the notice",
            MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.INVOKED)
        )
        assertFalse(
            "invoked reopen must not show the Option-B card",
            MicNoticeDecisions.showsAllowedDeadNotice(sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.INVOKED)
        )
    }

    @Test
    fun grantWhileReopenStillPendingKeepsNoticeUntilOutcomeKnown() {
        assertTrue(
            "pending reopen must keep the notice (never clear on grant before reopen ran)",
            MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.PENDING)
        )
        assertFalse(
            "pending is not refused yet",
            MicNoticeDecisions.showsAllowedDeadNotice(sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.PENDING)
        )
    }

    // reopen-fail -> notice persists (Option B wording state)
    @Test
    fun refusedReopenPersistsHonestStateUntilCallEnds() {
        val dead = MicNoticeDecisions.showsAllowedDeadNotice(
            sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.UNRESOLVED
        )
        assertTrue("refused reopen must persist the Option-B notice", dead)
        assertFalse(
            "refused reopen must turn the missing-mic card off (button would re-ask granted)",
            MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED)
        )
        assertFalse(
            "persisted state ends with the call",
            MicNoticeDecisions.showsAllowedDeadNotice(sip(CallPhase.ENDED), micGranted = true, MicReopenOutcome.REFUSED)
        )
        assertFalse(
            "held calls keep the deliberate silence",
            MicNoticeDecisions.showsAllowedDeadNotice(sip(CallPhase.ON_HOLD), micGranted = true, MicReopenOutcome.REFUSED)
        )
    }

    @Test
    fun refusedReopenNeverClaimsSoundOnRingingOrCellular() {
        assertFalse(
            MicNoticeDecisions.showsAllowedDeadNotice(sip(CallPhase.RINGING), micGranted = true, MicReopenOutcome.REFUSED)
        )
        val cellular = sip(CallPhase.ACTIVE).copy(transportType = CallTransportType.CELLULAR)
        assertFalse(
            MicNoticeDecisions.showsAllowedDeadNotice(cellular, micGranted = true, MicReopenOutcome.REFUSED)
        )
        assertFalse(
            MicNoticeDecisions.showsAllowedDeadNotice(null, micGranted = true, MicReopenOutcome.REFUSED)
        )
    }

    // user-muted grant -> B suppressed while deliberately muted (silence is wanted)
    @Test
    fun mutedGrantRefusedStaysSuppressedWhileMuted() {
        assertFalse(
            MicNoticeDecisions.showsAllowedDeadNotice(sip(CallPhase.ACTIVE, isMuted = true), micGranted = true, MicReopenOutcome.REFUSED)
        )
    }

    // grant-without-active-call -> no notice state, nothing to keep
    @Test
    fun grantWithoutLiveCallHasNoNoticeState() {
        assertFalse(
            MicNoticeDecisions.showsMicNotice(null, micGranted = true, MicReopenOutcome.INVOKED)
        )
        assertFalse(
            MicNoticeDecisions.showsAllowedDeadNotice(null, micGranted = true, MicReopenOutcome.REFUSED)
        )
    }

    @Test
    fun connectingGrantInvokedClearsAndRefusedPersists() {
        assertFalse(
            MicNoticeDecisions.showsMicNotice(sip(CallPhase.CONNECTING), micGranted = true, MicReopenOutcome.INVOKED)
        )
        assertTrue(
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.CONNECTING), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.UNRESOLVED
            )
        )
    }
}
