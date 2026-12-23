package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageFailureDetailTest {
    @Test
    fun `the phrase is shown as received and the code only without a phrase`() {
        assertEquals(" Not  Acceptable Here ", messageFailureDetail(488, " Not  Acceptable Here "))
        assertEquals("SIP 403", messageFailureDetail(403, ""))
        assertEquals("Delivery failed", messageFailureDetail(0, ""))
    }
}
