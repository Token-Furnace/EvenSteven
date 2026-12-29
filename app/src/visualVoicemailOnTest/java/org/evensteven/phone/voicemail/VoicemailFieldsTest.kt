package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoicemailFieldsTest {
    private val waiting = VoicemailState(phase = VoicemailPhase.WAITING_FOR_CARRIER, subscriptionId = 7)

    @Test
    fun resolverOnlyRunsWhileWaitingOnTheOptedInSim() {
        for (phase in listOf(VoicemailPhase.OFF, VoicemailPhase.READY)) {
            assertNull(waitingVoicemailPackage(waiting.copy(phase = phase), { error("SIM checked") }, { error("queried") }))
        }
        var queries = 0
        for (carrierId in listOf(null, 1)) {
            assertEquals("unavailable", waitingVoicemailPackage(waiting, { carrierId }, { queries++; "other" }))
        }
        assertEquals(0, queries)
        val result = waitingVoicemailPackage(waiting, { assertEquals(7, it); 1404 }) {
            assertEquals(7, it)
            queries++
            "org.example.dialer"
        }
        assertEquals(1, queries)
        assertEquals("org.example.dialer", result)
    }

    @Test
    fun emptyResolverDiffersFromUnavailable() {
        assertEquals("null", waitingVoicemailPackage(waiting, { 1404 }, { null }))
        assertEquals("unavailable", waitingVoicemailPackage(waiting, { 1404 }, { throw SecurityException() }))
        assertEquals("unavailable", waitingVoicemailPackage(waiting, { throw UnsupportedOperationException() }, { null }))
    }

    @Test
    fun callerIsANumberOrUnknown() {
        assertEquals("+15555550123", callerNumber("+15555550123@vvm.example.net"))
        assertEquals("5555550123", callerNumber("\"x\" <5555550123@vvm.example.net>"))
        assertNull(callerNumber("Restricted@vvm.example.net"))
        assertNull(callerNumber(""))
    }

    @Test
    fun internalDateAllowsAPaddedDay() {
        assertEquals(1_796_663_750_000L, parseInternalDate(" 7-Dec-2026 17:15:50 +0000"))
        assertEquals(1_796_663_750_000L, parseInternalDate("07-Dec-2026 13:15:50 -0400"))
        assertNull(parseInternalDate("yesterday"))
    }

    @Test
    fun onlyTelusItselfIsOffered() {
        assertEquals("7723", voicemailCarrierFor(1404)?.activationNumber)
        assertNull(voicemailCarrierFor(-1))
        assertNull(voicemailCarrierFor(1))
    }
}
