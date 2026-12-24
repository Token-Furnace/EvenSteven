package org.evensteven.phone.report

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #828: the contact e-mail rules the intake and the server share. */
class ReportEmailTest {

    @Test
    fun ordinaryAddressesAreValid() {
        for (address in listOf("a@b.co", "user.name@example.com", "o_x-y@sub.example.co.uk", "a@b.c.d")) {
            assertTrue(address, ReportEmail.isValid(address))
        }
    }

    @Test
    fun lengthIsThreeToTwoHundredFiftyFour() {
        assertFalse(ReportEmail.isValid("a@")) // two characters
        assertTrue(ReportEmail.isValid("a@b.c"))
        assertTrue(ReportEmail.isValid("a".repeat(250) + "@b.c")) // 254
        assertFalse(ReportEmail.isValid("a".repeat(251) + "@b.c")) // 255
        assertTrue(ReportEmail.isValid("a@b." + "c".repeat(250))) // 254
        assertFalse(ReportEmail.isValid("a@b." + "c".repeat(251))) // 255
    }

    @Test
    fun exactlyOneAtSign() {
        assertFalse(ReportEmail.isValid("a@b@c.d"))
        assertFalse(ReportEmail.isValid("ab.c.d"))
        assertFalse(ReportEmail.isValid("@b.c.d"))
        assertFalse(ReportEmail.isValid("a@"))
        assertFalse(ReportEmail.isValid("a@@b.c"))
    }

    @Test
    fun theLocalPartIsNotEmpty() {
        assertFalse(ReportEmail.isValid("@b.c"))
    }

    @Test
    fun theDomainHasADotAndNonEmptyLabels() {
        assertFalse(ReportEmail.isValid("a@b"))
        assertFalse(ReportEmail.isValid("a@b."))
        assertFalse(ReportEmail.isValid("a@.b"))
        assertFalse(ReportEmail.isValid("a@b..c"))
        assertFalse(ReportEmail.isValid("a@b.c."))
    }

    @Test
    fun spacesControlsAndTheForbiddenSetAreRefused() {
        assertFalse(ReportEmail.isValid("a b@c.d"))
        assertFalse(ReportEmail.isValid("a@b c.d"))
        assertFalse(ReportEmail.isValid("a\tb@c.d"))
        assertFalse(ReportEmail.isValid("a\nb@c.d"))
        assertFalse(ReportEmail.isValid("a\u0000b@c.d"))
        for (c in listOf('<', '>', '(', ')', ',', ';', ':', '"', '[', ']', '\\')) {
            assertFalse(ReportEmail.isValid("a${c}b@c.d"))
            assertFalse(ReportEmail.isValid("a@b${c}c.d"))
        }
    }

    @Test
    fun onlyAscii() {
        assertFalse(ReportEmail.isValid("üser@example.com"))
        assertFalse(ReportEmail.isValid("user@exämple.com"))
        assertFalse(ReportEmail.isValid("user@example.com\u007F"))
    }

    @Test
    fun emptyAndBlankAreNotAddresses() {
        assertFalse(ReportEmail.isValid(""))
        assertFalse(ReportEmail.isValid("   "))
    }
}
