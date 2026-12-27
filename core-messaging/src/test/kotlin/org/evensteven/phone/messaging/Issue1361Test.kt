package org.evensteven.phone.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Issue1361Test {

    @Test
    fun nonNanpInternationalNumbersAreRefusedButPlusOneStillWorks() {
        assertNull(NanpNumber.digits("+65 2345 6789"))
        assertNull(NanpNumber.digits("+47 2345 6789"))
        assertNull(NanpNumber.digits("(+65) 2345 6789"))
        assertNull(NanpNumber.digits("1+65 2345 6789"))
        assertNull(NanpNumber.digits("+1+65 2345 6789"))
        assertEquals("2345678901", NanpNumber.digits("(+1) 234-567-8901"))
        assertEquals("2345678901", NanpNumber.digits("+ 1 234 567 8901"))
        assertEquals("2345678901", NanpNumber.digits("+1 234-567-8901"))
    }
}
