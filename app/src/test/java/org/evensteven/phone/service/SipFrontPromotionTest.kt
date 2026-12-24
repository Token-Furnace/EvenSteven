package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SipFrontPromotionTest {

    private fun info(
        callId: String,
        phase: CallPhase,
        isConference: Boolean = false,
        localHold: org.evensteven.phone.model.LocalHoldState = org.evensteven.phone.model.LocalHoldState.IDLE,
    ) = UnifiedCallInfo(
        callId = callId,
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = callId,
        remoteNumber = "633",
        remoteName = "",
        isIncoming = false,
        phase = phase,
        localHold = localHold,
        isConference = isConference,
    )

    @Test
    fun `second call dialled without swap promotes when it talks and first is held`() {
        val first = info("a", CallPhase.ON_HOLD)
        val second = info("b", CallPhase.ACTIVE)
        assertTrue(SipCallTransitions.shouldPromoteSecondary(first, second))
    }

    @Test
    fun `even number of swaps ends with the talking call promoted each time`() {
        var front = info("a", CallPhase.ACTIVE)
        var secondary = info("b", CallPhase.ON_HOLD)
        // Swap 1: b resumes (ACTIVE), a held -> promote b.
        secondary = secondary.copy(phase = CallPhase.ACTIVE)
        front = front.copy(phase = CallPhase.ON_HOLD)
        assertTrue(SipCallTransitions.shouldPromoteSecondary(front, secondary))
        val afterSwap1Front = secondary
        val afterSwap1Secondary = front
        // Swap 2 (even): a resumes, b held -> promote a back.
        val resumedA = afterSwap1Secondary.copy(phase = CallPhase.ACTIVE)
        val heldB = afterSwap1Front.copy(phase = CallPhase.ON_HOLD)
        assertTrue(SipCallTransitions.shouldPromoteSecondary(heldB, resumedA))
        // Swap 3 and 4 keep alternating the same way.
        assertTrue(SipCallTransitions.shouldPromoteSecondary(resumedA.copy(phase = CallPhase.ON_HOLD), heldB.copy(phase = CallPhase.ACTIVE)))
        assertTrue(SipCallTransitions.shouldPromoteSecondary(heldB.copy(phase = CallPhase.ON_HOLD), resumedA.copy(phase = CallPhase.ACTIVE)))
    }

    @Test
    fun `no promotion while the front call is still talking`() {
        val first = info("a", CallPhase.ACTIVE)
        val second = info("b", CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.shouldPromoteSecondary(first, second))
    }

    @Test
    fun `no promotion for a ringing or dialling secondary`() {
        val first = info("a", CallPhase.ON_HOLD)
        assertFalse(SipCallTransitions.shouldPromoteSecondary(first, info("b", CallPhase.RINGING)))
        assertFalse(SipCallTransitions.shouldPromoteSecondary(first, info("b", CallPhase.DIALING)))
        assertFalse(SipCallTransitions.shouldPromoteSecondary(first, info("b", CallPhase.CONNECTING)))
    }

    @Test
    fun `no promotion over a conference front`() {
        val conference = info("a", CallPhase.ON_HOLD, isConference = true)
        assertFalse(SipCallTransitions.shouldPromoteSecondary(conference, info("b", CallPhase.ACTIVE)))
    }

    @Test
    fun `no promotion while the front hold is still unconfirmed`() {
        val pendingHold = info(
            "a", CallPhase.ON_HOLD,
            localHold = org.evensteven.phone.model.LocalHoldState.PENDING_HOLD,
        )
        assertFalse(SipCallTransitions.shouldPromoteSecondary(pendingHold, info("b", CallPhase.ACTIVE)))
    }

    @Test
    fun `no promotion when front is ending or idle`() {
        val secondary = info("b", CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.shouldPromoteSecondary(info("a", CallPhase.DISCONNECTING), secondary))
        assertFalse(SipCallTransitions.shouldPromoteSecondary(info("a", CallPhase.ENDED), secondary))
    }
}
