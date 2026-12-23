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

    @Test
    fun phraseIsTheStatusLineOnly_neverEmbeddedHeaders() {
        // RFC 3261 §7.2: the reason-phrase ends at the status line's CRLF.
        assertEquals(
            "Not Acceptable Here",
            SipEndReason.parse("SIP 488 Not Acceptable Here (Server: voip.ms)").phrase
        )
        assertEquals(
            "Not Acceptable Here",
            SipEndReason.parse(
                "SIP 488 Not Acceptable Here Server: user:pass@pbx.example\nsecond line"
            ).phrase
        )
        assertEquals(
            "Service Unavailable Reason: Q.850;cause=34",
            SipEndReason.parse("SIP 503 Service Unavailable Reason: Q.850;cause=34").phrase
        )
        // Only the Server value is cut for privacy: a phrase that itself
        // mentions Reason: is kept exactly as received.
        assertEquals(
            "Temporarily Unavailable - Reason: user busy",
            SipEndReason.parse("SIP 480 Temporarily Unavailable - Reason: user busy").phrase
        )
        // No phrase is invented from the code.
        assertEquals("", SipEndReason.parse("SIP 488").phrase)
        assertEquals("", SipEndReason.parse("488").phrase)
        // A line break after the code ends the status line: the next line is
        // never promoted to the main line.
        assertEquals("", SipEndReason.parse("SIP 403\r\nCall 1-900").phrase)
        assertEquals(
            "Forbidden",
            SipEndReason.parse("SIP 403 Forbidden\r\nCall 1-900").phrase
        )
        // Without a Server value nothing is trimmed or rewritten.
        assertEquals(
            "Service Unavailable -",
            SipEndReason.parse("SIP 503 Service Unavailable -").phrase
        )
        assertEquals("Besetzt 😀", SipEndReason.parse("SIP 486 Besetzt 😀").phrase)
    }

    @Test
    fun reasonHeaderIsParsedSeparatelyFromThePhrase() {
        // RFC 3326 §2: Reason: Q.850;cause=34 carries the PSTN cause. A Reason
        // header is a header LINE, so only a line-start occurrence parses.
        val withHeader = SipEndReason.parse("SIP 503 Service Unavailable\nReason: Q.850;cause=34")
        val header = parseReasonHeader(withHeader.raw)
        assertEquals("Q.850", header?.protocol)
        assertEquals(34, header?.cause)
        assertEquals("Service Unavailable", withHeader.phrase)
        // Phrase text mentioning cause= or an inline "Reason:" is not a
        // header line: no Q.850 cause is ever fabricated from it.
        assertNull(parseReasonHeader(SipEndReason.parse("SIP 503 x cause=34").raw))
        assertNull(
            parseReasonHeader(
                SipEndReason.parse("SIP 503 Service Unavailable Reason: Q.850;cause=34").raw
            )
        )
    }
}
