package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Issue #532: table tests for the terminal reason text built from
 * liblinphone's final response pieces. Pure function, no Core needed.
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

    // An answered call: RFC 3261 section 15 (BYE) and RFC 3326 section 2 (Reason).

    private fun answeredEnd(protocol: String?, code: Int, phrase: String, message: String) =
        SipEndReason.parse(answeredCallEndReasonText(protocol, code, phrase, message))

    @Test
    fun byeWithQ850CauseZeroIsNotSip400() {
        // On the wire: BYE + "Reason: Q.850;cause=0". liblinphone reports code 400.
        val end = answeredEnd("Q.850", 400, "", "Call ended")
        assertNull(end.code)
        assertEquals("Call ended", end.raw)
    }

    @Test
    fun byeWithAnyQ850CauseHasNoSipCode() {
        for (cause in listOf(16, 17, 31, 38, 102, 127)) {
            assertEquals("Call ended", answeredEnd("Q.850", cause, "Some text", "Call ended").raw)
        }
    }

    @Test
    fun byeWithoutReasonOrWithSipReasonIsANormalEnd() {
        assertEquals("Call ended", answeredEnd(null, 0, "", "Call ended").raw)
        assertEquals("Call ended", answeredEnd("SIP", 603, "Decline", "Call ended").raw)
    }

    @Test
    fun byeAfterRefusedVideoUpgradeDoesNotReportTheOldRefusal() {
        assertFalse(answeredEnd("SIP", 488, "Not Acceptable Here", "Call ended").isFinalResponse)
    }

    @Test
    fun realFailureAfterAnswerKeepsItsCode() {
        assertEquals(503, answeredEnd("SIP", 503, "IO error", "IO error").code)
        // RFC 3261 section 12.2.1.2: 408 and 481 end the dialog.
        assertEquals(408, answeredEnd("SIP", 408, "Request timeout", "Call ended").code)
        assertEquals(481, answeredEnd("SIP", 481, "Call Does Not Exist", "Call ended").code)
    }
}
