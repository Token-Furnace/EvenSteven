package org.evensteven.phone.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contact search across international (+CC ...) and national (0...) forms.
 *
 * A contact stored as "+44 7400 123456" must be findable when the user types
 * "07400 123456" (forward direction); same for Australia (+61/0) and India (+91/0).
 * Matching is unidirectional trunk-normalized containment:
 *   nationalDigits(contact.digitsOnly).contains(nationalDigits(typedDigits))
 * This matches the DialpadState / ContactGrouping implementation and preserves the
 * existing bob-style expectation: typing a longer international form must NOT match
 * a different contact whose shorter national digits are only a substring suffix
 * (see DialpadDecisionRegressionTest.quickContactMatches_plusPrefixedDigitsMatchByDigitsOnly).
 * Consequently the reverse direction (national stored -> international typed) is the
 * ambiguous bob-style case and intentionally does not match; only the forward direction
 * (international stored -> national typed) is fixed.
 */
class InternationalContactSearchTest {

    /** International stored -> national typed: should match after the trunk-zero fix. */
    private val casesMatch = listOf(
        "+44 7400 123456" to "07400 123456",   // UK
        "+61 400 000 000" to "0400 000 000",   // Australia
        "+91 98765 43210" to "098765 43210",   // India
        "+44 7400 123456" to "7400 123456",    // UK without trunk
        "+61 400 000 000" to "400 000 000",    // Australia without trunk
        "+91 98765 43210" to "98765 43210"     // India without trunk
    )

    @Test
    fun internationalStored_nationalTyped_matchByDigitsOnly() {
        for ((stored, typed) in casesMatch) {
            val storedDigits = DeviceContact.nationalDigits(DeviceContact.numberIndex(stored))
            val typedDigits = DeviceContact.nationalDigits(DeviceContact.searchDigits(typed, dialpadOnly = false))
            assertTrue(
                "$stored ($storedDigits) should match $typed ($typedDigits) after the trunk-zero fix",
                storedDigits.contains(typedDigits)
            )
        }
    }

    /** Reverse (national stored -> international typed) and wrong-country: must not match. */
    private val casesNoMatch = listOf(
        // reverse direction: ambiguous bob-style case (longer typed intl vs shorter stored national)
        "07400 123456" to "+44 7400 123456",   // UK reverse
        "0400 000 000" to "+61 400 000 000",   // Australia reverse
        "098765 43210" to "+91 98765 43210",   // India reverse
        "7400 123456" to "+44 7400 123456",    // reverse without trunk
        // wrong country / different number negative controls
        "+44 7400 123456" to "07500 123456",   // same trunk family, different number
        "+44 7400 123456" to "+1 555 123 4567", // different country
        "+61 400 000 000" to "0400 000 001"    // Australia different number
    )

    @Test
    fun reverseAndWrongCountry_doNotMatch() {
        for ((stored, typed) in casesNoMatch) {
            val storedDigits = DeviceContact.nationalDigits(DeviceContact.numberIndex(stored))
            val typedDigits = DeviceContact.nationalDigits(DeviceContact.searchDigits(typed, dialpadOnly = false))
            assertFalse(
                "$stored ($storedDigits) should not match $typed ($typedDigits)",
                storedDigits.contains(typedDigits)
            )
        }
    }
}
