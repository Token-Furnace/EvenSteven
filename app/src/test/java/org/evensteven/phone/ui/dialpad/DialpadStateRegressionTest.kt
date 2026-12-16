package org.evensteven.phone.ui.dialpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Behavioural regression tests for the pure dialpad input state extracted
 * from `DialpadSheet` (see `DialpadState.kt`): DTMF tone mapping, the
 * 3x4 key grid, seed-only initial number, tap/long-press/backspace
 * transitions, and the keyboard-mode toggle.
 *
 * [DialTone] is the pure stand-in for the Android `ToneGenerator`
 * constants; no Android-only APIs are referenced here.
 */
class DialpadStateRegressionTest {

    // =========================================================================
    // 9. DTMF tones and long-press output
    // =========================================================================

    @Test
    fun toneForDialDigit_mapsDigitsAndSymbols() {
        val expected = listOf(
            "0" to DialTone.DTMF_0,
            "1" to DialTone.DTMF_1,
            "2" to DialTone.DTMF_2,
            "3" to DialTone.DTMF_3,
            "4" to DialTone.DTMF_4,
            "5" to DialTone.DTMF_5,
            "6" to DialTone.DTMF_6,
            "7" to DialTone.DTMF_7,
            "8" to DialTone.DTMF_8,
            "9" to DialTone.DTMF_9,
            "*" to DialTone.DTMF_STAR,
            "#" to DialTone.DTMF_POUND
        )
        for ((digit, tone) in expected) {
            assertEquals("tone for '$digit'", tone, toneForDialDigit(digit))
        }
    }

    @Test
    fun toneForDialDigit_unknownInputsReturnNull() {
        for (digit in listOf("", "a", "+", "10", "-", " ", "sip")) {
            assertNull("tone for '$digit' must be null", toneForDialDigit(digit))
        }
    }

    @Test
    fun longPressDialOutput_plusOnlyForZero() {
        assertEquals("+", longPressDialOutput("0"))
        assertNull(longPressDialOutput("1"))
        assertNull(longPressDialOutput("5"))
        assertNull(longPressDialOutput("*"))
        assertNull(longPressDialOutput("#"))
        assertNull(longPressDialOutput(""))
        assertNull(longPressDialOutput("00"))
    }

    // =========================================================================
    // 9. Key grid shape, order, captions and tones
    // =========================================================================

    @Test
    fun dialKeyRows_hasFourRowsOfThreeInDialOrder() {
        assertEquals(4L, DIAL_KEY_ROWS.size.toLong())
        for ((index, row) in DIAL_KEY_ROWS.withIndex()) {
            assertEquals("row $index must have 3 keys", 3L, row.size.toLong())
        }
        assertEquals(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"),
            DIAL_KEY_ROWS.flatten().map { it.digit }
        )
    }

    @Test
    fun dialKeyRows_lettersMatchKeypadCaptions() {
        assertEquals(
            listOf("", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ", "", "+", ""),
            DIAL_KEY_ROWS.flatten().map { it.letters }
        )
    }

    @Test
    fun dialKeyRows_tonesMatchDigitsInOrder() {
        assertEquals(
            listOf(
                DialTone.DTMF_1, DialTone.DTMF_2, DialTone.DTMF_3,
                DialTone.DTMF_4, DialTone.DTMF_5, DialTone.DTMF_6,
                DialTone.DTMF_7, DialTone.DTMF_8, DialTone.DTMF_9,
                DialTone.DTMF_STAR, DialTone.DTMF_0, DialTone.DTMF_POUND
            ),
            DIAL_KEY_ROWS.flatten().map { it.tone }
        )
    }

    @Test
    fun dialKeyRows_zeroKeyHasPlusCaptionAndStarPoundHaveEmptyLetters() {
        val byDigit = DIAL_KEY_ROWS.flatten().associateBy { it.digit }
        assertEquals("+", byDigit.getValue("0").letters)
        assertEquals("", byDigit.getValue("*").letters)
        assertEquals("", byDigit.getValue("#").letters)
        assertEquals("ABC", byDigit.getValue("2").letters)
        assertEquals("PQRS", byDigit.getValue("7").letters)
    }

    @Test
    fun dialKeyRows_rowsAreExactly123_456_789_star0Hash() {
        assertEquals(
            listOf(
                listOf(
                    DialKeySpec("1", "", DialTone.DTMF_1),
                    DialKeySpec("2", "ABC", DialTone.DTMF_2),
                    DialKeySpec("3", "DEF", DialTone.DTMF_3)
                ),
                listOf(
                    DialKeySpec("4", "GHI", DialTone.DTMF_4),
                    DialKeySpec("5", "JKL", DialTone.DTMF_5),
                    DialKeySpec("6", "MNO", DialTone.DTMF_6)
                ),
                listOf(
                    DialKeySpec("7", "PQRS", DialTone.DTMF_7),
                    DialKeySpec("8", "TUV", DialTone.DTMF_8),
                    DialKeySpec("9", "WXYZ", DialTone.DTMF_9)
                ),
                listOf(
                    DialKeySpec("*", "", DialTone.DTMF_STAR),
                    DialKeySpec("0", "+", DialTone.DTMF_0),
                    DialKeySpec("#", "", DialTone.DTMF_POUND)
                )
            ),
            DIAL_KEY_ROWS
        )
    }

    // =========================================================================
    // 8/9. Input state transitions
    // =========================================================================

    @Test
    fun dialpadInput_seededReturnsInputVerbatim() {
        assertEquals("sip:alice@acme.com", DialpadInput.seeded("sip:alice@acme.com"))
        assertEquals("200", DialpadInput.seeded("200"))
        assertEquals("", DialpadInput.seeded(""))
        assertEquals(" 200 ", DialpadInput.seeded(" 200 "))
    }

    @Test
    fun dialpadInput_appendDigitAppendsDigit() {
        assertEquals("1", DialpadInput.appendDigit("", "1"))
        assertEquals("200", DialpadInput.appendDigit("20", "0"))
        assertEquals("12*", DialpadInput.appendDigit("12", "*"))
        assertEquals("*101#", DialpadInput.appendDigit("*101", "#"))
    }

    @Test
    fun dialpadInput_appendLongPress_zeroAddsPlusOtherKeysUnchanged() {
        assertEquals("+", DialpadInput.appendLongPress("", "0"))
        assertEquals("1+", DialpadInput.appendLongPress("1", "0"))
        assertEquals("12", DialpadInput.appendLongPress("12", "5"))
        assertEquals("12", DialpadInput.appendLongPress("12", "*"))
        assertEquals("12", DialpadInput.appendLongPress("12", "#"))
        assertEquals("12", DialpadInput.appendLongPress("12", "1"))
    }

    @Test
    fun dialpadInput_backspaceDropsLastCharacterAndIsSafeOnEmpty() {
        assertEquals("20", DialpadInput.backspace("200"))
        assertEquals("", DialpadInput.backspace("2"))
        assertEquals("", DialpadInput.backspace(""))
        assertEquals("sip:alice@acme.co", DialpadInput.backspace("sip:alice@acme.com"))
    }

    @Test
    fun dialpadInput_toggleKeyboardModeFlipsBothWays() {
        assertEquals(true, DialpadInput.toggleKeyboardMode(false))
        assertEquals(false, DialpadInput.toggleKeyboardMode(true))
        assertEquals(false, DialpadInput.toggleKeyboardMode(DialpadInput.toggleKeyboardMode(false)))
        assertEquals(true, DialpadInput.toggleKeyboardMode(DialpadInput.toggleKeyboardMode(true)))
    }
}
