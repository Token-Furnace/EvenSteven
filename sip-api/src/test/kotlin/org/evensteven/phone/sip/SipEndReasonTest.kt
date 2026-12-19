package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #532: the engine-neutral end-reason parser. The linphone adapter
 * emits `"SIP <code> <phrase>"`, the baresip adapter forwards the shim's
 * bare `"<code> <phrase>"` (or plain text); both forms and junk must map
 * deterministically without inventing a code.
 */
class SipEndReasonTest {

    @Test
    fun parsesBothEngineCodeForms() {
        val linphone = SipEndReason.parse("SIP 488 Not Acceptable Here")
        assertEquals(488, linphone.code)
        assertEquals("Not Acceptable Here", linphone.phrase)
        val baresip = SipEndReason.parse("488 Not acceptable here")
        assertEquals(488, baresip.code)
        assertEquals("Not acceptable here", baresip.phrase)
        assertEquals(486, SipEndReason.parse("  SIP 486 Busy Here  ").code)
        assertEquals(603, SipEndReason.parse("SIP 603 Decline").code)
        assertEquals(503, SipEndReason.parse("503 Service Unavailable").code)
        // A code without a phrase keeps the code.
        assertEquals("488", SipEndReason.parse("488").display)
    }

    @Test
    fun plainTextHasNoCodeAndKeepsRaw() {
        for (text in listOf("Call ended normally", "local hangup", "Call ended", "normal")) {
            val parsed = SipEndReason.parse(text)
            assertNull("$text must not invent a code", parsed.code)
            assertEquals(text, parsed.raw)
            assertEquals(text, parsed.display)
            assertFalse(parsed.isFinalResponse)
        }
        assertEquals(SipEndReason(null, "", null, ""), SipEndReason.parse("   "))
    }

    @Test
    fun rejectsNonCodeNumbers() {
        for (text in listOf(
            "SIP 48 Busy", "SIP 4880 Weird", "error 488 happened",
            "4860 seconds elapsed", "SIP 999 Out of range"
        )) {
            assertNull(text, SipEndReason.parse(text).code)
        }
    }

    @Test
    fun classifiesFinalResponses() {
        assertTrue(SipEndReason.parse("SIP 488 Not Acceptable Here").isFinalResponse)
        assertTrue(SipEndReason.parse("SIP 488 Not Acceptable Here").isMediaRejection)
        assertTrue(SipEndReason.parse("SIP 486 Busy Here").isBusy)
        assertFalse(SipEndReason.parse("SIP 486 Busy Here").isMediaRejection)
        // 2xx and provisional responses are not rejections.
        assertFalse(SipEndReason.parse("SIP 200 OK").isFinalResponse)
        assertFalse(SipEndReason.parse("SIP 180 Ringing").isFinalResponse)
        assertFalse(SipEndReason.parse("call ended").isFinalResponse)
    }

    @Test
    fun serverOnlyWhenEmbeddedInText() {
        assertNull(SipEndReason.parse("SIP 488 Not Acceptable Here").server)
        assertEquals(
            "voip.ms",
            SipEndReason.parse("SIP 488 Not Acceptable Here (Server: voip.ms)").server
        )
    }
}
