package org.evensteven.phone.service

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.*
import org.junit.Test

class SipCallTransitionsCanAttachIncomingTest {
    private fun liveCall(
        id: String = "sip-1",
        phase: CallPhase = CallPhase.INCOMING,
        lineId: CallLineId? = CallLineId.Sip("acc-1")
    ): UnifiedCallInfo = UnifiedCallInfo(
        callId = id,
        transportType = CallTransportType.SIP,
        lineId = lineId,
        lineLabel = "Office SIP",
        remoteNumber = "+1555000101",
        remoteName = "Sip Remote",
        isIncoming = true,
        phase = phase
    )

    private fun canAttach(
        current: UnifiedCallInfo? = liveCall(),
        callId: String = "sip-1",
        connectionCallId: String? = "sip-1",
        connectionAccountId: String = "acc-1",
        connectionIsIncoming: Boolean = true,
        alreadyBound: Boolean = false,
        engineLive: Boolean = true
    ): Boolean = SipCallTransitions.canAttachIncoming(
        current = current,
        callId = callId,
        connectionCallId = connectionCallId,
        connectionAccountId = connectionAccountId,
        connectionIsIncoming = connectionIsIncoming,
        alreadyBound = alreadyBound,
        engineLive = engineLive
    )

    @Test fun liveMatchingUnboundConnectionAttaches() {
        assertTrue(canAttach())
    }

    @Test fun nullCurrentIsRejected() {
        assertFalse(canAttach(current = null))
    }

    @Test fun callIdMismatchIsRejected() {
        assertFalse(canAttach(current = liveCall(id = "sip-2")))
        assertFalse(canAttach(connectionCallId = "sip-2"))
        assertFalse(canAttach(connectionCallId = null))
    }

    @Test fun wrongAccountIsRejected() {
        assertFalse(canAttach(connectionAccountId = "acc-2"))
        assertFalse(canAttach(current = liveCall(lineId = null)))
        assertFalse(canAttach(current = liveCall(lineId = CallLineId.Sip("acc-2"))))
    }

    @Test fun nonIncomingPhaseIsRejected() {
        assertFalse(canAttach(current = liveCall(phase = CallPhase.ACTIVE)))
        assertFalse(canAttach(current = liveCall(phase = CallPhase.CONNECTING)))
    }

    @Test fun blankIdIsRejected() {
        assertFalse(canAttach(callId = ""))
        assertFalse(canAttach(callId = "   "))
    }

    @Test fun alreadyBoundConnectionIsRejected() {
        assertFalse(canAttach(alreadyBound = true))
    }

    @Test fun outgoingConnectionIsRejected() {
        assertFalse(canAttach(connectionIsIncoming = false))
    }

    // #55: snapshot still says INCOMING, but the engine no longer holds the
    // call live (remote cancelled / answered elsewhere, callback not yet
    // processed into the snapshot). Attach/ring must be refused.
    @Test fun staleEngineCallIsRejectedEvenWhenSnapshotRinging() {
        assertFalse(canAttach(engineLive = false))
    }

    @Test fun liveEngineCallAttachesWhenSnapshotMatches() {
        assertTrue(canAttach(engineLive = true))
    }
}
