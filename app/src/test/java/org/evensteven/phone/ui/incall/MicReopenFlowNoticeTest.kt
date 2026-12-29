package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.sip.MicReopenRefusal
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249mic suggestion 2 failing-first pins (pure decisions): the notice clears
 * only after microphone sound has been counted (Invoked + flow PROVEN).
 * No sound -> the notice persists despite Invoked (UNRESOLVED keeps it while
 * the watch waits; DEAD hands it to the honest Option-B card). RED on the
 * stacked head (MicReopenFlow absent) -> GREEN with the fix.
 */
class MicReopenFlowNoticeTest {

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

    @Test
    fun invokedWithoutCountedSoundHidesDeniedWordingDespiteInvoked() {
        assertFalse(
            "Invoked alone must never show denied wording while the mic restarts",
            MicNoticeDecisions.showsMicNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.INVOKED, MicReopenFlow.UNRESOLVED
            )
        )
        assertFalse(
            "unresolved is not the Option-B card yet",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.INVOKED, MicReopenFlow.UNRESOLVED
            )
        )
    }

    @Test
    fun invokedWithCountedSoundClearsNoticeOnlyThen() {
        assertFalse(
            "Invoked + stream-proven clears the notice",
            MicNoticeDecisions.showsMicNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.INVOKED, MicReopenFlow.PROVEN
            )
        )
        assertFalse(
            "proven never shows the Option-B card",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.INVOKED, MicReopenFlow.PROVEN
            )
        )
    }

    @Test
    fun leverRanButSoundNeverCountedTransitionsToHonestPersistedCard() {
        assertFalse(
            "dead flow turns the missing-mic card off (Option-B owns the state)",
            MicNoticeDecisions.showsMicNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.INVOKED, MicReopenFlow.DEAD
            )
        )
        assertTrue(
            "dead flow after lever ran keeps the honest persisted Option-B card",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.INVOKED, MicReopenFlow.DEAD
            )
        )
        assertFalse(
            "persisted state ends with the call",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ENDED), micGranted = true, MicReopenOutcome.INVOKED, MicReopenFlow.DEAD
            )
        )
        assertFalse(
            "held calls keep the deliberate silence",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ON_HOLD), micGranted = true, MicReopenOutcome.INVOKED, MicReopenFlow.DEAD
            )
        )
        assertFalse(
            "deliberately muted grant stays suppressed",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE, isMuted = true), micGranted = true, MicReopenOutcome.INVOKED, MicReopenFlow.DEAD
            )
        )
    }

    @Test
    fun refusalCallEndedAloneNeverCards() {
        assertFalse(
            "a refusal whose only reason is the call ended must never card",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.DEAD,
                refusal = MicReopenRefusal.CALL_ENDED
            )
        )
        assertFalse(
            "call-ended refusal hides even while unresolved",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.UNRESOLVED,
                refusal = MicReopenRefusal.CALL_ENDED
            )
        )
    }

    @Test
    fun failureCardOnlyWhileNoSoundReallyGoesOut() {
        assertFalse(
            "sound really going out suppresses the failure card despite refusal",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.DEAD,
                soundAdvancing = true
            )
        )
        assertTrue(
            "no advancing sound keeps the honest card",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.DEAD
            )
        )
    }

    @Test
    fun refusedStillPersistsAndPendingHidesDeniedWording() {
        assertTrue(
            "refused unresolved keeps the Option-B card",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.UNRESOLVED
            )
        )
        assertTrue(
            "refused dead keeps the honest card",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.DEAD
            )
        )
        assertFalse(
            "pending grant hides denied wording while the mic restarts (only while really denied)",
            MicNoticeDecisions.showsMicNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.PENDING, MicReopenFlow.UNRESOLVED
            )
        )
    }

    @Test
    fun refusedWithCountedSoundClearsStaleWarning() {
        assertFalse(
            "refused but microphone sound counted clears the stale Option-B card",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.PROVEN
            )
        )
        assertFalse(
            "stale cleared leaves no missing-mic notice either",
            MicNoticeDecisions.showsMicNotice(
                sip(CallPhase.ACTIVE), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.PROVEN
            )
        )
        assertFalse(
            "held stays suppressed even proven",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ON_HOLD), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.PROVEN
            )
        )
        assertFalse(
            "muted stays suppressed even proven",
            MicNoticeDecisions.showsAllowedDeadNotice(
                sip(CallPhase.ACTIVE, isMuted = true), micGranted = true, MicReopenOutcome.REFUSED, MicReopenFlow.PROVEN
            )
        )
    }
}
