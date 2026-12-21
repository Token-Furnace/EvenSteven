package org.evensteven.phone.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #738 D3: the per-line voip.ms sending-DID save gate.
 *
 * Pure JVM pins for [voipMsDidSaveAction]: blank clears, invalid input is
 * refused without saving, and valid input saves the normalized ten digits.
 * Placeholder numbers only (226-555-0100 style).
 */
class VoipMsDidRowTest {

    private fun actionOf(field: String): VoipMsDidSaveAction = voipMsDidSaveAction(field)

    @Test
    fun blankAndWhitespaceInputClearsTheStoredDid() {
        val blanks = listOf("", " ", "   ", "\t", "\n", " \t\n ")
        blanks.forEach { input ->
            assertEquals("input=${input.replace("\n", "\\n").replace("\t", "\\t")}", VoipMsDidSaveAction.Clear, actionOf(input))
        }
    }

    @Test
    fun validTenDigitNumbersSaveNormalizedDigits() {
        val valid = linkedMapOf(
            "2265550100" to "2265550100",
            "+12265550100" to "2265550100",
            "12265550100" to "2265550100",
            "+1 (226) 555-0100" to "2265550100",
            "226-555-0100" to "2265550100",
            "(226) 555.0100" to "2265550100",
            " 2265550100 " to "2265550100",
            "2265550100@pbx.local" to "2265550100",
            "sip:2265550100@pbx.local" to "2265550100",
            "12655550100" to "2655550100",
        )
        valid.forEach { (input, expected) ->
            assertEquals("input=$input", VoipMsDidSaveAction.Save(expected), actionOf(input))
        }
    }

    @Test
    fun invalidInputIsRefusedAndNothingIsSaved() {
        val invalid = listOf(
            "bob",
            "22655501OO",
            "226555010a",
            "226555010",      // 9 digits
            "22655501001",    // 11 digits not leading 1: digits() does not drop
            "22655501000",    // 11 digits starting 2
            "0265550100",     // area code starts 0
            "1265555010",     // 10 digits starting 1 is not a NANP number
            "2261550100",     // office code starts 1
            "2260550100",     // office code starts 0
            "+44 20 7946 0958", // non-NANP international
            "2265550100 ext 1",
        )
        invalid.forEach { input ->
            assertEquals("input=$input", VoipMsDidSaveAction.Refuse, actionOf(input))
        }
    }

    @Test
    fun refuseIsNeverSaveAndSaveAlwaysCarriesTenDigits() {
        val inputs = listOf("", "bob", "2265550100", "+12265550100", "226555010", "22655501001")
        inputs.forEach { input ->
            when (val action = actionOf(input)) {
                VoipMsDidSaveAction.Clear -> Unit
                VoipMsDidSaveAction.Refuse -> Unit
                is VoipMsDidSaveAction.Save -> {
                    assertEquals("input=$input", 10, action.did.length)
                    assertEquals("input=$input", action.did, action.did.filter(Char::isDigit))
                }
            }
        }
    }
}
