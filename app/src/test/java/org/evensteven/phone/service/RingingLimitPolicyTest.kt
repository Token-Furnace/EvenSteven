package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RingingLimitPolicyTest {

    @Test
    fun firesForUnansweredOutgoingRingingCall() {
        assertTrue(
            shouldFireRingingLimit(
                isIncoming = false,
                connectedAtMs = 0L,
                phase = CallPhase.RINGING,
                earlyMediaFlowing = false,
            )
        )
    }

    @Test
    fun standsDownWhenCallHasConnectedOrIsActiveOrHeld() {
        assertFalse(eligible(connectedAtMs = 1L))
        assertFalse(eligible(phase = CallPhase.ACTIVE))
        assertFalse(eligible(phase = CallPhase.ON_HOLD))
    }

    @Test
    fun standsDownForEarlyMedia() {
        assertFalse(eligible(earlyMediaFlowing = true))
    }

    @Test
    fun doesNotFireForIncomingCalls() {
        assertFalse(eligible(isIncoming = true))
    }

    @Test
    fun standsDownAfterUserOrNetworkEndBegins() {
        // User End moves the call to DISCONNECTING; a completed remote end is
        // ENDED. Both must prevent a late watchdog callback from sending CANCEL.
        assertFalse(eligible(phase = CallPhase.DISCONNECTING))
        assertFalse(eligible(phase = CallPhase.ENDED))
        assertFalse(eligible(phase = CallPhase.IDLE))
    }

    @Test
    fun firedMarkerIsConsumedOnceForTheEndChainAndThenCleared() {
        val firedKeys = FiredRingingLimitKeys()
        firedKeys.add("call-1")

        assertTrue(firedKeys.consume("call-1"))
        assertFalse(firedKeys.consume("call-1"))
        assertFalse(firedKeys.consume("other-call"))
    }

    private fun eligible(
        isIncoming: Boolean = false,
        connectedAtMs: Long = 0L,
        phase: CallPhase = CallPhase.RINGING,
        earlyMediaFlowing: Boolean = false,
    ): Boolean = shouldFireRingingLimit(
        isIncoming = isIncoming,
        connectedAtMs = connectedAtMs,
        phase = phase,
        earlyMediaFlowing = earlyMediaFlowing,
    )
}
