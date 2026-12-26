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

    @Test
    fun blockingAndAllowingMoveANumberBetweenTheLists() {
        val (deny, allow) = withScreenedNumber(emptySet(), setOf("+1 519 555 1234", "201"), " 519-555-1234 ", block = true)!!
        assertEquals(setOf("519-555-1234") to setOf("201"), deny to allow)
        assertEquals(true, isNumberBlocked(deny, "15195551234"))
        assertEquals(
            emptySet<String>() to setOf("201", "+15195551234"),
            withScreenedNumber(deny, allow, "+15195551234", block = false),
        )
    }

    @Test
    fun hiddenAndSipNamedCallersCannotBeBlockedByNumber() {
        for (caller in listOf("", "anonymous", "201@pbx.example", "alice2")) {
            assertEquals(false, canScreenNumber(caller))
            assertEquals(null, withScreenedNumber(emptySet(), emptySet(), caller, block = true))
        }
    }
}
