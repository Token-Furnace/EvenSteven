package org.evensteven.phone.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contact search across international (+CC ...) and national (0...) forms.
 *
 * A contact stored as "+44 7400 123456" must be findable when the user types
 * "07400 123456", and vice versa; same for Australia (+61/0) and India (+91/0).
 * Matching is by digit containment on `digitsOnly` (searchDigits with
 * dialpadOnly = false, the path used by DialpadState / ContactGrouping), so the
 * international and national forms of the same number currently do NOT match:
 *   stored "+44 7400 123456" -> digitsOnly "447400123456"
 *   typed    "07400 123456"  -> queryDigits  "07400123456"
 *   "447400123456".contains("07400123456") == false
 */
class InternationalContactSearchTest {

    private val cases = listOf(
        "+44 7400 123456" to "07400 123456",   // UK
        "07400 123456" to "+44 7400 123456",   // UK reverse
        "+61 400 000 000" to "0400 000 000",   // Australia
        "0400 000 000" to "+61 400 000 000",   // Australia reverse
        "+91 98765 43210" to "098765 43210",   // India
        "098765 43210" to "+91 98765 43210",   // India reverse
        "+44 7400 123456" to "7400 123456",    // UK without trunk
        "7400 123456" to "+44 7400 123456"     // reverse without trunk
    )

    @Test
    fun internationalAndNationalFormsOfSameNumber_matchByDigitsOnly() {
        for ((stored, typed) in cases) {
            val storedDigits = DeviceContact.nationalDigits(DeviceContact.numberIndex(stored))
            val typedDigits = DeviceContact.nationalDigits(DeviceContact.searchDigits(typed, dialpadOnly = false))
            assertTrue(
                "$stored ($storedDigits) should match $typed ($typedDigits) after the trunk-zero fix",
                storedDigits.contains(typedDigits) || typedDigits.contains(storedDigits)
            )
        }
    }

    @Test
    fun differentInternationalNumbers_doNotFalseMatch() {
        val unrelated = listOf(
            "+44 7400 123456" to "07500 123456",   // same trunk family, different number
            "+44 7400 123456" to "+1 555 123 4567", // different country
            "+61 400 000 000" to "0400 000 001",   // Australia different number
        )
        for ((stored, typed) in unrelated) {
            val storedDigits = DeviceContact.nationalDigits(DeviceContact.numberIndex(stored))
            val typedDigits = DeviceContact.nationalDigits(DeviceContact.searchDigits(typed, dialpadOnly = false))
            assertFalse(
                "$stored ($storedDigits) should not match $typed ($typedDigits)",
                storedDigits.contains(typedDigits) || typedDigits.contains(storedDigits)
            )
        }
    }
}
