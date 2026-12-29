package org.evensteven.phone.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
        for (caller in listOf("", "-1", "-2", "-3", "anonymous", "201@pbx.example", "alice2")) {
            assertEquals(false, canScreenNumber(caller))
            assertEquals(null, withScreenedNumber(emptySet(), emptySet(), caller, block = true))
        }
    }

    @Test
    fun aPrivateMarkerInAnOldListDoesNotBlockARealShortCode() {
        val old = setOf("-1")
        assertEquals(false, isNumberBlocked(old, "1"))
        assertEquals(old to setOf("1"), withScreenedNumber(old, emptySet(), "1", block = false))
        assertEquals(true, isNumberBlocked(setOf("1"), "1"))
    }

    @Test
    fun countryAwareKey_equatesNationalAndInternational_withHomeCountry() {
        val national = screeningNumberKey("07400123456", "GB")
        val international = screeningNumberKey("+447400123456", "GB")
        assertEquals(national, international)
    }

    @Test
    fun countryAwareKey_neverFoldsDifferentCountries() {
        val gbNational = screeningNumberKey("07400123456", "GB")
        val frInternational = screeningNumberKey("+33612345678", "GB")
        assertNotEquals(gbNational, frInternational)
    }

    @Test
    fun countryAwareKey_withoutRegion_keepsLegacyNanpBehaviour() {
        assertEquals(screeningNumberKey("5199144202"), screeningNumberKey("+15199144202"))
    }

    @Test
    fun isNumberBlocked_isCountryAware() {
        val deny = setOf("07400123456")
        assertEquals(true, isNumberBlocked(deny, "+447400123456", "GB"))
        assertEquals(false, isNumberBlocked(deny, "+33612345678", "GB"))
    }

    @Test
    fun withScreenedNumber_isCountryAwareAndStoresAsTyped() {
        val (deny, allow) = withScreenedNumber(
            emptySet(), setOf("+447400123456"), "07400123456", block = true, regionIso = "GB"
        )!!
        assertEquals(setOf("07400123456"), deny)
        assertEquals(emptySet<String>(), allow)
        // Stored as typed (the national form the user typed), not rewritten.
        assertEquals(true, isNumberBlocked(deny, "+447400123456", "GB"))
    }
}
