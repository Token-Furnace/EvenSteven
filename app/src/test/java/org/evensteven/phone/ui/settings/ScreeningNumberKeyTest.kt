package org.evensteven.phone.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreeningNumberKeyTest {

    @Test
    fun nanpFormsShareOneKey() {
        val expected = "5195551234"

        assertEquals(expected, screeningNumberKey("519-555-1234"))
        assertEquals(expected, screeningNumberKey("1-519-555-1234"))
        assertEquals(expected, screeningNumberKey("+1 519 555 1234"))
        assertEquals(expected, screeningNumberKey("+15195551234"))
        assertEquals(expected, screeningNumberKey("15195551234"))
    }

    @Test
    fun nonNanpDigitsKeepFullInternationalDigits() {
        assertEquals("442071234567", screeningNumberKey("+44 20 7123 4567"))
    }

    @Test
    fun nonAsciiDigitsDoNotBecomeAKey() {
        assertEquals("", screeningNumberKey("５５５"))
    }
}
