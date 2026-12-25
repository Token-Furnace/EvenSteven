package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #1227 follow-up: MEDIA_INTERRUPTED badges the active call; other phases untouched. */
class SipMediaInterruptedBadgeTest {

    private fun info(phase: CallPhase) = UnifiedCallInfo(
        callId = "sip-1",
        transportType = CallTransportType.SIP,
        lineId = org.evensteven.phone.model.CallLineId.Sip("acc-1"),
        lineLabel = "Office SIP",
        remoteNumber = "633",
        remoteName = "",
        isIncoming = false,
        phase = phase,
    )

    @Test
    fun mediaInterrupted_badgesActiveCallOnly() {
        val active = info(CallPhase.ACTIVE)
        val badged = SipCallTransitions.mediaInterrupted(active, active.callId, "Connection lost")
        assertEquals("Connection lost", badged?.detailBadge)
        assertEquals(CallPhase.ACTIVE, badged?.phase)

        assertNull(SipCallTransitions.mediaInterrupted(info(CallPhase.DIALING), "sip-1", "Connection lost"))
        assertNull(SipCallTransitions.mediaInterrupted(info(CallPhase.ON_HOLD), "sip-1", "Connection lost"))
        assertNull(SipCallTransitions.mediaInterrupted(active, "other", "Connection lost"))
        assertNull(SipCallTransitions.mediaInterrupted(null, "sip-1", "Connection lost"))
    }
}
