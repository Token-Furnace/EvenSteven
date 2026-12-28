package org.evensteven.phone.screening.scamcallcheck

import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ES-PEI23 ENGINE: eligibility skip matrix as pure code (spec line 11).
 * All numbers made-up (555 pattern / fictional); never real caller numbers.
 */
class ScamCallCheckNumbersTest {

    private fun caller(
        number: String? = "+15550100100",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
        homeCountry: String? = "US",
        afterEmergencyCall: Boolean = false,
        sipAddress: String? = null,
    ) = ScamCallCheckCaller(number, presentation, identity, homeCountry, afterEmergencyCall, sipAddress)

    @Test fun `after emergency call window skips every caller`() {
        assertEquals(
            ScamCallCheckSkip.AFTER_EMERGENCY_CALL,
            ScamCallCheckNumbers.skip(caller(afterEmergencyCall = true))
        )
    }

    @Test fun `withheld presentation skips`() {
        assertEquals(
            ScamCallCheckSkip.WITHHELD_OR_ANONYMOUS,
            ScamCallCheckNumbers.skip(caller(presentation = CallerPresentation.WITHHELD))
        )
    }

    @Test fun `sip anonymous address skips`() {
        assertEquals(
            ScamCallCheckSkip.WITHHELD_OR_ANONYMOUS,
            ScamCallCheckNumbers.skip(caller(sipAddress = "anonymous@anonymous.invalid"))
        )
        assertEquals(
            ScamCallCheckSkip.WITHHELD_OR_ANONYMOUS,
            ScamCallCheckNumbers.skip(caller(sipAddress = "sip:anonymous@pbx.example"))
        )
    }

    @Test fun `unknown and unavailable presentation skip unattributable`() {
        assertEquals(
            ScamCallCheckSkip.UNATTRIBUTABLE_PRESENTATION,
            ScamCallCheckNumbers.skip(caller(presentation = CallerPresentation.UNKNOWN))
        )
        assertEquals(
            ScamCallCheckSkip.UNATTRIBUTABLE_PRESENTATION,
            ScamCallCheckNumbers.skip(caller(presentation = CallerPresentation.UNAVAILABLE))
        )
    }

    @Test fun `emergency digits skip in every dialing variant`() {
        for (n in listOf("911", "+911", "1911", "112", "999", "000", "0911")) {
            assertEquals("n=$n", ScamCallCheckSkip.EMERGENCY, ScamCallCheckNumbers.skip(caller(number = n)))
        }
    }

    @Test fun `emergency-looking long number is not emergency`() {
        // Nothing longer that merely starts with a core matches.
        assertNull(ScamCallCheckNumbers.skip(caller(number = "+12025550143")))
    }

    @Test fun `saved contact skips`() {
        assertEquals(
            ScamCallCheckSkip.SAVED_CONTACT,
            ScamCallCheckNumbers.skip(caller(identity = CallerIdentity.Saved("Mom")))
        )
    }

    @Test fun `unverified contacts skip fail open`() {
        assertEquals(
            ScamCallCheckSkip.UNVERIFIED_CONTACT,
            ScamCallCheckNumbers.skip(caller(identity = CallerIdentity.ContactsUnavailable))
        )
        assertEquals(
            ScamCallCheckSkip.UNVERIFIED_CONTACT,
            ScamCallCheckNumbers.skip(caller(identity = CallerIdentity.LookupError))
        )
    }

    @Test fun `allowed number skips`() {
        val config = ScreeningConfig(explicitAllow = setOf("+12025550143"))
        assertEquals(
            ScamCallCheckSkip.ALLOWED_NUMBER,
            ScamCallCheckNumbers.skip(caller(number = "+12025550143"), config)
        )
        // Same number national form still allowed (NANP-canonical matching).
        assertEquals(
            ScamCallCheckSkip.ALLOWED_NUMBER,
            ScamCallCheckNumbers.skip(caller(number = "2025550143"), config)
        )
    }

    @Test fun `ineligible numbers skip non-dialable short invalid`() {
        val cases = listOf(
            null, "", " ", "+", "12345", // short / blank
            "5550100", // 7 digits short
            "notanumber", // letters
            "+155501001001234567890", // too long (16 digits)
        )
        for (n in cases) {
            assertEquals("n=$n", ScamCallCheckSkip.INELIGIBLE_NUMBER, ScamCallCheckNumbers.skip(caller(number = n)))
        }
    }

    @Test fun `unassigned country prefix is non-dialable`() {
        assertEquals(
            ScamCallCheckSkip.INELIGIBLE_NUMBER,
            ScamCallCheckNumbers.skip(caller(number = "+9995550100"))
        )
    }

    @Test fun `invalid nanp shape skips`() {
        // Exchange starting 1 invalid in real NANP even for a known area code.
        assertEquals(
            ScamCallCheckSkip.INELIGIBLE_NUMBER,
            ScamCallCheckNumbers.skip(caller(number = "+12021550143"))
        )
    }

    @Test fun `eligible made-up number passes the matrix`() {
        assertNull(ScamCallCheckNumbers.skip(caller(number = "+12025550143")))
        assertNull(ScamCallCheckNumbers.skip(caller(number = "2025550143"))) // NANP national 10-digit
        assertNull(ScamCallCheckNumbers.skip(caller(number = "+442071234567", homeCountry = "GB")))
    }

    @Test fun `canonical international digits are digits only with country code`() {
        assertEquals("12025550143", ScamCallCheckNumbers.canonicalInternationalDigits("+12025550143", "US"))
        assertEquals("12025550143", ScamCallCheckNumbers.canonicalInternationalDigits("2025550143", "US"))
        assertEquals("12025550143", ScamCallCheckNumbers.canonicalInternationalDigits("(202) 555-0143", "US"))
        assertEquals("442071234567", ScamCallCheckNumbers.canonicalInternationalDigits("+442071234567", "GB"))
        assertEquals("442071234567", ScamCallCheckNumbers.canonicalInternationalDigits("00442071234567", "GB"))
        assertNull(ScamCallCheckNumbers.canonicalInternationalDigits("12345", "US"))
        assertNull(ScamCallCheckNumbers.canonicalInternationalDigits(null, "US"))
    }

    @Test fun `lookup digits equal canonical international digits`() {
        assertEquals(
            ScamCallCheckNumbers.canonicalInternationalDigits("+12025550143", "US"),
            ScamCallCheckNumbers.lookupDigits("+12025550143", "US")
        )
    }
}
