package org.evensteven.phone.service

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #833 svc-e job 2: pure no-final-response timeout class detection rules
 * (brief item 3) plus the class verdict mapping (item 4) and the failure-slot
 * bridge (item 5). Host-testable, no android.* types.
 */
class SipCallTransitionsNoFinalResponseTest {

    private fun outgoingNeverConnected(
        id: String = "sip-1",
        transportType: CallTransportType = CallTransportType.SIP,
        isIncoming: Boolean = false,
        connectedAtMs: Long = 0L,
        isConference: Boolean = false
    ): UnifiedCallInfo = UnifiedCallInfo(
        callId = id,
        transportType = transportType,
        lineId = CallLineId.Sip("acc-1"),
        lineLabel = "Office SIP",
        remoteNumber = "+1555000101",
        remoteName = "Sip Remote",
        isIncoming = isIncoming,
        phase = CallPhase.DIALING,
        connectedAtMs = connectedAtMs,
        isConference = isConference
    )

    // ------------------------------------------------------------- detection

    @Test
    fun provisionalOnlyEndFiresForSilentNetworkTimeout() {
        assertTrue(
            SipCallTransitions.isProvisionalOnlyEnd(
                outgoingNeverConnected(), "Call ended", locallyEnded = false, mediaLostEnd = false
            )
        )
        assertTrue(
            SipCallTransitions.isProvisionalOnlyEnd(
                outgoingNeverConnected(), "100 Trying", locallyEnded = false, mediaLostEnd = false
            )
        )
    }

    @Test
    fun finalsAreNeverProvisionalOnly() {
        val base = outgoingNeverConnected()
        for (reason in listOf(
            "SIP 486 Busy Here", "486 Busy", "SIP 603 Decline", "603 Decline",
            "SIP 480 Temporarily Unavailable", "SIP 487 Request Terminated", "487",
            "SIP 600 Busy Everywhere"
        )) {
            assertFalse(
                reason,
                SipCallTransitions.isProvisionalOnlyEnd(base, reason, locallyEnded = false, mediaLostEnd = false)
            )
        }
    }

    @Test
    fun reasonHeaderFinalCauseIsAFinal() {
        val base = outgoingNeverConnected()
        assertFalse(
            SipCallTransitions.isProvisionalOnlyEnd(
                base, "Reason: SIP;cause=487;text=\"Request Terminated\"", false, false
            )
        )
        assertFalse(
            SipCallTransitions.isProvisionalOnlyEnd(
                base, "Reason: SIP;cause=603;text=\"Decline\"", false, false
            )
        )
        assertFalse(
            SipCallTransitions.isProvisionalOnlyEnd(
                base, "Reason: SIP;cause=486;text=\"Busy\"", false, false
            )
        )
    }

    @Test
    fun locallyEndedAlwaysSuppressedEvenWithFinal487InText() {
        assertFalse(
            SipCallTransitions.isProvisionalOnlyEnd(
                outgoingNeverConnected(), "SIP 487 Request Terminated", locallyEnded = true, mediaLostEnd = false
            )
        )
        assertFalse(
            SipCallTransitions.isProvisionalOnlyEnd(
                outgoingNeverConnected(), "Call ended", locallyEnded = true, mediaLostEnd = false
            )
        )
    }

    @Test
    fun mediaLostEndKeepsItsOwnPath() {
        assertFalse(
            SipCallTransitions.isProvisionalOnlyEnd(
                outgoingNeverConnected(), "Call ended", locallyEnded = false, mediaLostEnd = true
            )
        )
    }

    @Test
    fun incomingConnectedCellularAllExcluded() {
        val incoming = outgoingNeverConnected(isIncoming = true)
        assertFalse(SipCallTransitions.isProvisionalOnlyEnd(incoming, "Call ended", false, false))
        val cellular = outgoingNeverConnected(transportType = CallTransportType.CELLULAR)
        assertFalse(SipCallTransitions.isProvisionalOnlyEnd(cellular, "Call ended", false, false))
        val connected = outgoingNeverConnected(connectedAtMs = 1234L)
        assertFalse(SipCallTransitions.isProvisionalOnlyEnd(connected, "Call ended", false, false))
        assertFalse(SipCallTransitions.isProvisionalOnlyEnd(null, "Call ended", false, false))
    }

    @Test
    fun oneXxInReasonTextCountsProvisionalNotFinal() {
        assertTrue(
            SipCallTransitions.isProvisionalOnlyEnd(
                outgoingNeverConnected(), "SIP 180 Ringing", false, false
            )
        )
        assertTrue(
            SipCallTransitions.isProvisionalOnlyEnd(
                outgoingNeverConnected(), "Reason: SIP;cause=180;text=\"Ringing\"", false, false
            )
        )
    }

    // ------------------------------------------------------------- verdict

    @Test
    fun classMappingFromObservations() {
        val empty = SipCallTransitions.noFinalResponseClass(emptyList(), 5000L)
        assertEquals("noFinal-100only", empty.classKey)
        assertEquals(SipCallTransitions.RetryAdvice.retryLater, empty.retryAdvice)
        assertEquals(SipCallTransitions.Blame.network, empty.blame)
        assertTrue(empty.provisionalOnly)
        assertEquals(5000L, empty.waitDurationMs)

        val ringing = SipCallTransitions.noFinalResponseClass(listOf(180), 5000L)
        assertEquals("noFinal-180ringing", ringing.classKey)
        assertEquals(SipCallTransitions.RetryAdvice.retryLater, ringing.retryAdvice)
        assertEquals(SipCallTransitions.Blame.farEnd, ringing.blame)

        val early = SipCallTransitions.noFinalResponseClass(listOf(183), 5000L)
        assertEquals("noFinal-earlyMedia", early.classKey)
        assertEquals(SipCallTransitions.Blame.network, early.blame)

        val both = SipCallTransitions.noFinalResponseClass(listOf(180, 183), 5000L)
        assertEquals("noFinal-earlyMedia", both.classKey)
        assertEquals(listOf(180, 183), both.lastProvisionalCodes)
    }

    @Test
    fun fallbackClassCoversUnexpectedCodes() {
        val fb = SipCallTransitions.noFinalResponseClass(listOf(200), 0L)
        assertEquals("noFinal-unknown", fb.classKey)
        assertEquals(SipCallTransitions.RetryAdvice.retryLater, fb.retryAdvice)
        assertEquals(SipCallTransitions.Blame.network, fb.blame)
    }

    // ------------------------------------------------------------- bridge

    @Test
    fun bridgeMergesClassFieldsWithoutIdentity() {
        val klass = SipCallTransitions.noFinalResponseClass(listOf(180, 183), 7000L)
        val chain = SipCallTransitions.causeChainForNoFinalResponse(klass, endedAtMs = 123456L)
        // B3: a provisional code (183) is progress, not the failure code -
        // sipStatus stays null; provisionals are carried separately.
        assertNull(chain.sipStatus)
        assertFalse(chain.isIncoming)
        assertTrue(chain.neverConnected)
        assertTrue(chain.provisionalOnly)
        assertEquals(123456L, chain.endedAtMs)
        assertEquals("noFinal-earlyMedia", chain.classKey)
        assertEquals(listOf(180, 183), chain.lastProvisionalCodes)
        assertEquals(7000L, chain.waitDurationMs)
        assertEquals("retry-later", chain.retryAdvice)
        assertEquals("network", chain.blame)
    }

    @Test
    fun bridgeEmptyObservationsSipStatusNull() {
        val klass = SipCallTransitions.noFinalResponseClass(emptyList(), 0L)
        val chain = SipCallTransitions.causeChainForNoFinalResponse(klass, endedAtMs = 7L)
        assertNull(chain.sipStatus)
        assertTrue(chain.provisionalOnly)
    }
}
