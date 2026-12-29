package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerCountryTest {
    private fun home(number: String?) = CallerCountry.of(number, "CA")

    @Test fun `area code tells the plus one countries apart`() {
        assertEquals("CA", home("+1 902 555 0100"))
        assertEquals("US", home("+12125550100"))
        assertEquals("JM", home("+18765550100"))
        assertEquals("DO", home("+18095550100"))
        assertEquals("PR", home("+17875550100"))
    }

    @Test fun `longest prefix wins`() {
        assertEquals("GB", home("+442079460000"))
        assertEquals("RU", home("+74951234567"))
        assertEquals("KZ", home("+77271234567"))
    }

    @Test fun `numbers without plus are read as the home country writes them`() {
        assertEquals("CA", home("9025550100"))
        assertEquals("CA", home("19025550100"))
        assertEquals("GB", home("011442079460000"))
        assertEquals("CA", CallerCountry.of("0019025550100", "DE"))
        assertNull(CallerCountry.of("9025550100", "DE"))
        assertNull(CallerCountry.of("9025550100", null))
    }

    @Test fun `unclear numbers have no country`() {
        for (number in listOf(null, "", "201", "911", "5550100", "+18005550100", "+15555550100", "+1902", "+8835100001234", "+999123456789")) {
            assertNull(number, home(number))
        }
    }

    @Test fun `every country is in exactly one group`() {
        val listed = CountryGroup.entries.flatMap { it.countries }
        assertEquals(listed.size, listed.toSet().size)
        assertEquals(CallerCountry.all, listed.toSet())
        assertEquals(setOf("BM", "CA", "GL", "MX", "PM", "US"), CountryGroup.NORTH_AMERICA.countries)
    }

    @Test fun `anonymous SIP callers follow RFC 3323`() {
        for (hidden in listOf("anonymous", "Anonymous@sip.example.com", "sip:anonymous@anonymous.invalid;user=phone", "x@anonymous.invalid")) {
            assertTrue(hidden, SipCaller.isAnonymous(hidden))
        }
        for (shown in listOf("", "9025550100", "alice@example.com", "anonymous1@example.com")) {
            assertFalse(shown, SipCaller.isAnonymous(shown))
        }
    }

    @Test fun `only number shaped SIP users are phone numbers`() {
        assertEquals("+19025550100", SipCaller.phoneNumber("sip:+19025550100@example.com"))
        assertNull(SipCaller.phoneNumber("alice123@example.com"))
    }

    @Test fun `emergency window lasts 48 hours`() {
        val end = 1_000L + EmergencyCallbackWindow.DURATION_MS
        assertFalse(EmergencyCallbackWindow.isOpen(0, 5))
        assertTrue(EmergencyCallbackWindow.isOpen(1_000, end - 1))
        assertFalse(EmergencyCallbackWindow.isOpen(1_000, end))
        assertTrue(EmergencyCallbackWindow.isOpen(1_000, 500))
    }

    @Test fun `international digits reads national trunk forms via reader`() {
        // RU trunk 8 dropped, cc7
        assertEquals("79123456789", CallerCountry.internationalDigits("8 912 345-67-89", "RU"))
        // IT keeps leading 0 (significant zero)
        assertEquals("390212345678", CallerCountry.internationalDigits("02 1234 5678", "IT"))
        // GB drops trunk 0
        assertEquals("442079460018", CallerCountry.internationalDigits("020 7946 0018", "GB"))
        // unknown country fail-closed null stays
        assertNull(CallerCountry.internationalDigits("020 7946 0018", null))
        // unattributable never guessed
        assertNull(CallerCountry.internationalDigits("12345", "GB"))
        // explicit + respected
        assertEquals("442079460018", CallerCountry.internationalDigits("+44 20 7946 0018", "GB"))
        // 011 exit code from NANP home still works
        assertEquals("442079460000", CallerCountry.internationalDigits("011442079460000", "US"))
        // 00 exit code from non-NANP home still works
        assertEquals("19025550100", CallerCountry.internationalDigits("0019025550100", "DE"))
        // NANP 10-digit home behaviour preserved
        assertEquals("12025550100", CallerCountry.internationalDigits("2025550100", "US"))
    }
}
