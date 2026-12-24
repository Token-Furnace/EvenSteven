package org.evensteven.phone.scamcheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * ES-PEI23 single-writer shared reporting helper tests (agreed interface
 * names): template-only URL, hostile digits rejected hard, classification
 * predicates. Made-up numbers only (555-pattern); never real caller numbers.
 */
class ScamCallCheckTest {

    @Test fun `canonical international digits digits-only with country code`() {
        assertEquals("12025550143", ScamCallCheck.canonicalInternationalDigits("+12025550143", "US"))
        assertNull(ScamCallCheck.canonicalInternationalDigits("12345", "US"))
        assertNull(ScamCallCheck.canonicalInternationalDigits(null, "US"))
    }

    @Test fun `report url trusted fixed template only`() {
        assertEquals(
            "https://scamcallcheck.com/number/12025550143#report",
            ScamCallCheck.reportUrl("12025550143")
        )
    }

    @Test fun `hostile digits never build a report url`() {
        val hostile = listOf("", "+12025550143", "1234567", "1234567890123456",
            "12025550143#report", "../admin", "<script>", "12025 550143", "12025550143?x=1")
        hostile.forEach { d ->
            try {
                ScamCallCheck.reportUrl(d)
                fail("hostile digits must throw: $d")
            } catch (e: IllegalArgumentException) {
                // expected: hard reject, never build URL
            }
        }
    }

    @Test fun `never response links anywhere in helper`() {
        // source pin: template prefix/suffix constants only, no contribute/response URL
        val src = java.io.File("src/main/java/org/evensteven/phone/scamcheck/ScamCallCheck.kt").readText()
        assertTrue(src.contains("https://scamcallcheck.com/number/"))
        assertFalse(src.contains("contribute"))
        assertFalse(src.contains("requestReviewOrRemoval"))
    }

    @Test fun `classification predicates`() {
        assertTrue(ScamCallCheck.isAnonymous(""))
        assertTrue(ScamCallCheck.isAnonymous("anonymous@invalid"))
        assertFalse(ScamCallCheck.isAnonymous("+12025550143"))
        assertTrue(ScamCallCheck.isAmbiguous("12345", "US"))
        assertFalse(ScamCallCheck.isAmbiguous("+12025550143", "US"))
        assertTrue(ScamCallCheck.isNonDialable("ABC123"))
        assertFalse(ScamCallCheck.isNonDialable("+1-202-555-0143"))
        assertTrue(ScamCallCheck.isEmergencyDigits("911"))
        assertTrue(ScamCallCheck.isEmergencyDigits("0911"))
        assertTrue(ScamCallCheck.isEmergencyDigits("+1911".filter { it.isDigit() }))
        assertFalse(ScamCallCheck.isEmergencyDigits("9115550143"))
    }

    @Test fun `raw guard letters hash star pause wait comma slash semicolon per class`() {
        listOf("#5551234", "*5551234", "555,1234", "555p1234", "555P1234", "555w1234", "555W1234",
            "555/1234", "555;1234", "555#123*4", "ABC555").forEach { hostile ->
            assertTrue("non-dialable $hostile", ScamCallCheck.isNonDialable(hostile))
            assertEquals("ineligible $hostile", null, ScamCallCheck.canonicalInternationalDigits(hostile, "US"))
        }
        // formatting that legitimately collapses is still eligible
        assertFalse(ScamCallCheck.isNonDialable("+1-202-555-0143"))
        assertFalse(ScamCallCheck.isNonDialable("(202) 555 0143"))
    }

    @Test fun `report template hostile digits never build url`() {
        listOf("12a45678", "1234567#", "1234567890123456x").forEach { hostile ->
            try {
                ScamCallCheck.reportUrl(hostile)
                throw AssertionError("hostile $hostile must throw")
            } catch (e: IllegalArgumentException) {
                // fail-closed: no URL
            }
        }
        assertEquals("https://scamcallcheck.com/number/12025550143#report", ScamCallCheck.reportUrl("12025550143"))
    }
}
