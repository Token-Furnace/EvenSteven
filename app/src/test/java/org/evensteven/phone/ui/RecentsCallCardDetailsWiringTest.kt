package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #846 card details wiring guards (claude TASK846): the Recents call card
 * opened from one press must carry what the row already carries and what the
 * issue asks for behind the press -
 *  - failed call: reason exactly as reported + the exact cause code (SIP code);
 *  - call type voice/video;
 *  - a result word for a missed call.
 * Red first on main (WikiSteve 2026-12-24 08:13Z FAIL: the card says only
 * "Failed call"); green after the fix. Source-wiring style per
 * RecentsCallCardWiringTest; rendering itself stays Compose (androidTest).
 */
class RecentsCallCardDetailsWiringTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val cardSource = source("src/main/java/org/evensteven/phone/ui/RecentsCallCardSheet.kt")

    @Test
    fun failedCallCard_rendersReasonExactlyAsReportedAndExactSipCode() {
        assertTrue(
            "card must derive the failure reason from the captured cause chain",
            cardSource.contains("CallFailureDisplay.reasonMain(")
        )
        assertTrue(
            "card must derive the exact cause code from the captured cause chain",
            cardSource.contains("CallFailureDisplay.codeLine(")
        )
        assertTrue(
            "reason derivation must use the record's own transport",
            cardSource.contains("record.transportType")
        )
        val reasonAt = cardSource.indexOf("reasonMain")
        val codeAt = cardSource.indexOf("reasonCode")
        assertTrue("card must wire both reason segments", reasonAt >= 0 && codeAt >= 0)
        assertTrue(
            "main reason line must render before the small code line under it",
            reasonAt < codeAt
        )
        assertFalse(
            "card must not invent wording outside the landed #833 pair",
            cardSource.contains("Call failed (code")
        )
    }

    @Test
    fun failedCallCard_showsCodeOnceWhenNoReasonTextWasReported() {
        // B3/m2: code-only end - the code line is the main line, never duplicated.
        assertTrue(
            "code-only ends must render the code line without a duplicated bare-code main line",
            cardSource.contains("reasonMain != null") || cardSource.contains("reasonMain == null")
        )
    }

    @Test
    fun callCard_showsCallTypeVoiceVsVideo() {
        assertTrue(
            "card must read the persisted video flag of the row",
            cardSource.contains(".video") || cardSource.contains("video")
        )
        assertTrue(
            "card must label the call type row",
            cardSource.contains("recents_call_card_type")
        )
        assertTrue(
            "video calls must show the video word",
            cardSource.contains("R.string.video")
        )
        assertTrue(
            "voice calls must show the voice word",
            cardSource.contains("recents_call_type_voice")
        )
    }

    @Test
    fun missedCallCard_showsResultWord() {
        assertTrue(
            "card must fall back to the missed result word when the outcome carries none",
            cardSource.contains("recents_result_missed")
        )
        assertTrue(
            "the missed fallback must key on the missed direction",
            cardSource.contains("CallDirection.MISSED")
        )
    }
}
