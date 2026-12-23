package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageFailureDetailTest {
    @Test
    fun `code and phrase are shown as received and never invented`() {
        assertEquals("SIP 488  Not  Acceptable Here ", messageFailureDetail(488, " Not  Acceptable Here "))
        assertEquals("SIP 403", messageFailureDetail(403, ""))
        assertEquals("io error", messageFailureDetail(0, "io error"))
        assertEquals("Delivery failed", messageFailureDetail(0, ""))
    }
}
