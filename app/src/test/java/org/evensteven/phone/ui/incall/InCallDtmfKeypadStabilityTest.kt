package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #749 S20 DTMF sequence corruption: the typed-digit strip above the
 * in-call keypad used to be inserted only once the first digit was accepted.
 * That pushed the whole keypad down by one text line (+8dp) mid-call; taps at
 * fixed coordinates (the S20 evidence was captured with adb taps calibrated on
 * the digit-less keypad) then landed one keypad row above the intended key.
 * The PBX decodes are exactly that one-row-up map:
 * `7,0 -> 78` ; `1,2 -> 1` ; `7,0,*,8,# -> 78759` ;
 * `1..9,0,*,# -> 1123456879` (and gap-independent, since the shift persists).
 *
 * The fix composes the strip unconditionally with `minLines = 1`, so the
 * keypad geometry never changes while the call is live. This module has no
 * Robolectric/Compose UI test infrastructure, so these are source-presence
 * pins on InCallScreen.kt (wiring, not pixels) in the style of
 * InCallLandscapeOnHoldTest; the visual proof stays with the emulator/phone
 * lane.
 */
class InCallDtmfKeypadStabilityTest {

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
    ).first { it.exists() }.readText()

    @Test
    fun dtmfStripIsNeverConditionallyInserted() {
        assertFalse(
            "the typed-digit strip must not be inserted/removed on the first digit: " +
                "that moves the keypad under the finger (#749)",
            screen.contains("if (dtmfTyped.isNotEmpty())")
        )
    }

    @Test
    fun dtmfStripReservesOneLineBeforeTheKeypad() {
        val strip = screen.substringAfter("// In-call DTMF Keypad Overlay")
        assertTrue("the strip must render the typed digits", strip.contains("text = dtmfTyped"))
        assertTrue(
            "the strip must reserve its line when empty (minLines = 1)",
            strip.contains("minLines = 1")
        )
        val keypadAt = strip.indexOf("InCallDtmfKeypad(")
        assertTrue("the keypad must follow the strip in the same column", keypadAt > 0)
        assertTrue(
            "the reserved strip line must precede the keypad",
            strip.indexOf("minLines = 1") < keypadAt
        )
    }
}
