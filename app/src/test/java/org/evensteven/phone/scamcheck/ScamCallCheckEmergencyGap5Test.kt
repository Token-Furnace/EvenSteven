package org.evensteven.phone.scamcheck

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 review #1180 gap5 repair pins for the shared helper's
 * locale-aware emergency test. Choice per class (review text): emergency and
 * local-core digits are NEVER reported and never looked up with the line's
 * lookup consent ON and OFF alike; known local cores classified (CL 133/131,
 * CO 123), unknown locales' core-shaped digits fail-safe protected. Nothing
 * longer that merely starts with a core matches. Made-up 555 numbers only;
 * emergency cores appear only as classification values.
 */
class ScamCallCheckEmergencyGap5Test {

    @Test
    fun `global cores unchanged one arg`() {
        assertTrue(ScamCallCheck.isEmergencyDigits("911"))
        assertTrue(ScamCallCheck.isEmergencyDigits("0911"))
        assertTrue(ScamCallCheck.isEmergencyDigits("+1911".filter { it.isDigit() }))
        assertFalse(ScamCallCheck.isEmergencyDigits("9115550143"))
    }

    @Test
    fun `known local cores classified with locale`() {
        assertTrue(ScamCallCheck.isEmergencyDigits("133", "CL"))
        assertTrue(ScamCallCheck.isEmergencyDigits("131", "CL"))
        assertTrue(ScamCallCheck.isEmergencyDigits("0133", "CL"))
        assertTrue(ScamCallCheck.isEmergencyDigits("56133", "CL"))
        assertTrue(ScamCallCheck.isEmergencyDigits("56133", "US")) // number's own country
        assertTrue(ScamCallCheck.isEmergencyDigits("123", "CO"))
        assertTrue(ScamCallCheck.isEmergencyDigits("57123", "CO"))
        assertTrue(ScamCallCheck.isEmergencyDigits("57123", null))
        assertFalse(ScamCallCheck.isEmergencyDigits("1335550143", "CL"))
        assertFalse(ScamCallCheck.isEmergencyDigits("56133012345", "CL"))
    }

    @Test
    fun `unknown locale core-shaped digits fail-safe protected`() {
        assertTrue(ScamCallCheck.isEmergencyDigits("190", "BR"))
        assertTrue(ScamCallCheck.isEmergencyDigits("190", null))
        assertTrue(ScamCallCheck.isEmergencyDigits("111", "NZ"))
        assertFalse(ScamCallCheck.isEmergencyDigits("+15550100100", "BR"))
        assertFalse(ScamCallCheck.isEmergencyDigits("5550100", "BR"))
    }
}
