package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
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
}
