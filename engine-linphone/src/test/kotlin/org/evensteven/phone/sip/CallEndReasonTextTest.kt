package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #532: table tests for the terminal reason text built from
 * liblinphone's final response pieces. Pure function, no Core needed.
 *
 * Issue #1102: [suppressSipPrefix] cases - a code liblinphone derived from
 * a BYE/CANCEL `Reason: Q.850;...` header (cause 0 maps to protocolCode
 * 400) must render as the plain hangup text without the "SIP <code>"
 * prefix so downstream cannot read it as a peer final SIP response.
 */
class CallEndReasonTextTest {

    @Test
    fun finalResponseKeepsCodeAndPhrase() {
        assertEquals(
            "SIP 488 Not Acceptable Here",
            callEndReasonText(488, "Not Acceptable Here", "Call ended")
        )
        assertEquals("SIP 486 Busy Here", callEndReasonText(486, "Busy Here", "Call ended"))
    }

    @Test
    fun missingTextFallsBackHonestly() {
        assertEquals("SIP 503 io error", callEndReasonText(503, "", "io error"))
        assertEquals("Call ended normally", callEndReasonText(0, "", "Call ended normally"))
        assertEquals("SIP 488", callEndReasonText(488, "", ""))
        assertEquals("", callEndReasonText(0, "", ""))
    }

    @Test
    fun unansweredFinalResponseUnchangedWithSuppressionOff() {
        // #532 / #1102: unanswered calls' final responses keep code+phrase
        // byte-identically; the suppression flag is false there.
        assertEquals("SIP 486 Busy Here", callEndReasonText(486, "Busy Here", "Call ended", suppressSipPrefix = false))
        assertEquals("SIP 503 io error", callEndReasonText(503, "", "io error", suppressSipPrefix = false))
        assertEquals(
            "SIP 400 Call ended",
            callEndReasonText(400, "", "Call ended", suppressSipPrefix = false)
        )
    }

    @Test
    fun answeredByeQ850Cause0RendersPlainHangupText() {
        // Issue #1102: answered call ended by remote BYE carrying
        // Reason: Q.850;cause=0 -> liblinphone protocolCode 400 must not
        // render the "SIP 400" prefix; phrase/message fallback exactly as
        // the plain path.
        assertEquals("Call ended", callEndReasonText(400, "", "Call ended", suppressSipPrefix = true))
        assertEquals(
            "Normal call clearing",
            callEndReasonText(400, "Normal call clearing", "Call ended", suppressSipPrefix = true)
        )
        assertEquals("Call ended normally", callEndReasonText(400, "", "Call ended normally", suppressSipPrefix = true))
        assertEquals("", callEndReasonText(400, "", "", suppressSipPrefix = true))
    }

    @Test
    fun answeredErrorStillSurfacesWithoutSuppression() {
        // Issue #1102: genuine post-answer failures keep the code+phrase;
        // Error-state ends are never suppressed (SIP-protocol codes).
        assertEquals("SIP 503 io error", callEndReasonText(503, "", "io error"))
        assertEquals("SIP 408 Request timeout", callEndReasonText(408, "Request timeout", "Call ended"))
        assertEquals(
            "SIP 481 Call/Transaction Does Not Exist",
            callEndReasonText(481, "Call/Transaction Does Not Exist", "Call ended")
        )
    }

    @Test
    fun q850Cause16ShapeUnchanged() {
        // Issue #1102: cause=16 (normal call clearing) keeps today's
        // rendering byte-identically; its code is not a peer-final class.
        assertEquals(
            "SIP 16 Normal call clearing",
            callEndReasonText(16, "Normal call clearing", "Call ended")
        )
        assertEquals("SIP 16 Call ended", callEndReasonText(16, "", "Call ended"))
    }

    @Test
    fun q850SuppressionVerdict_table() {
        // #1102 follow-up: pure verdict gate behind the suppression.
        // Answered BYE Q.850 cause0 (derived 400): suppress.
        assertTrue(q850SipPrefixSuppressed("Q.850", 400, answered = true, isErrorState = false))
        // Case-insensitive protocol + in-class code.
        assertTrue(q850SipPrefixSuppressed("q.850", 503, answered = true, isErrorState = false))
        // Unanswered: genuine finals keep their prefix.
        assertFalse(q850SipPrefixSuppressed("Q.850", 400, answered = false, isErrorState = false))
        // Error state: transport/media failures keep today's rendering.
        assertFalse(q850SipPrefixSuppressed("Q.850", 400, answered = true, isErrorState = true))
        // Genuine SIP protocol never suppressed (incl. pre-answer 400).
        assertFalse(q850SipPrefixSuppressed("SIP", 400, answered = true, isErrorState = false))
        assertFalse(q850SipPrefixSuppressed("SIP", 503, answered = true, isErrorState = false))
        // Cause 16 (code 16): outside the peer-final class, unchanged.
        assertFalse(q850SipPrefixSuppressed("Q.850", 16, answered = true, isErrorState = false))
        // Unknown/missing protocol: never suppress.
        assertFalse(q850SipPrefixSuppressed(null, 400, answered = true, isErrorState = false))
    }
}
