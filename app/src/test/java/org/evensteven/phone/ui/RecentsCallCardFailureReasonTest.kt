package org.evensteven.phone.ui

import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.model.CallFailureFields
import org.evensteven.phone.model.CallTransportType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #833 card-reason (S20-measured comment 8046167726): the Recents row shows the
 * failure reason ("Busy Here", "SIP 486") but the card behind one press shows
 * Line/Direction/Time/actions and no reason/code. The fix must show the SAME two
 * lines in RecentsCallCardSheet from the row's own source
 * (CallFailureDisplay.lines on the record's captured cause chain), below
 * Direction, no new wording.
 *
 * Source-wiring style per RecentsCallCardWiringTest / RecentsCallCardDetailsWiringTest
 * (#846 branch precedent, DB-independent parts); the expected two lines are
 * mirror-derived read-only exactly as the row derives them, so the pinned
 * strings are CallFailureDisplay.lines' own output, never invented here.
 */
class RecentsCallCardFailureReasonTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val cardSource = source("src/main/java/org/evensteven/phone/ui/RecentsCallCardSheet.kt")
    private val contactSource = source("src/main/java/org/evensteven/phone/ui/contacts/ContactCardSheet.kt")

    private val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")

    /** Mirror of the row wiring (RecentsTab RecentRowItem): lines from the captured cause chain. */
    private fun rowLines(fields: CallFailureFields?, transport: CallTransportType): CallFailureDisplay.Lines? =
        fields?.let { CallFailureDisplay.lines(it, transport, words) }

    @Test
    fun failedSipBusyHere_cardShowsSameTwoLinesAsRowBelowDirection() {
        // Synthetic failed-call fakes: SIP 486 Busy Here, exactly the measured shape.
        val fields = CallFailureFields(sipStatus = 486, sipPhrase = "Busy Here")
        val lines = rowLines(fields, CallTransportType.SIP)
        assertEquals("The line is busy", lines?.main)
        assertEquals("SIP 486", lines?.small)

        // The card must derive the pair from the row's own source, never re-word it.
        assertTrue(
            "card must derive the failure pair from CallFailureDisplay.lines like the row",
            cardSource.contains("CallFailureDisplay.lines(")
        )
        assertTrue(
            "card must read the record's captured cause chain",
            cardSource.contains("record.failureFields")
        )
        assertTrue(
            "card must use the record's own transport",
            cardSource.contains("record.transportType")
        )
        assertTrue(
            "card must use the row's translated words",
            cardSource.contains("callFailureWords(")
        )
        assertFalse(
            "card must not hardcode reason wording",
            cardSource.contains("Busy Here")
        )
        // Reason entry below Direction: the Direction row precedes the reason render.
        val directionAt = cardSource.indexOf("recents_call_card_direction")
        val mainAt = cardSource.indexOf("lines.main")
        val smallAt = cardSource.indexOf("lines.small")
        assertTrue("Direction entry must exist", directionAt >= 0)
        assertTrue("main reason line must render", mainAt >= 0)
        assertTrue("small code line must render", smallAt >= 0)
        assertTrue("Reason entry must sit below Direction", mainAt > directionAt)
        assertTrue("main reason line before small code line", mainAt < smallAt)
    }

    @Test
    fun failedSip486NoPhrase_cardShowsCallNotConnected_sip486Small() {
        // Code-only end (486, no reason phrase): the vague main line per main control, small is "SIP 486".
        val fields = CallFailureFields(sipStatus = 486)
        val lines = rowLines(fields, CallTransportType.SIP)
        assertEquals("Call not connected", lines?.main)
        assertEquals("SIP 486", lines?.small)
    }

    @Test
    fun failedSipCodeOnly_codeRenderedOnceNoDuplicatedMain() {
        // Code-only end (486, no reason phrase): vague main per main control,
        // small is "SIP 486", code exactly once.
        val fields = CallFailureFields(sipStatus = 486)
        val lines = rowLines(fields, CallTransportType.SIP)
        assertEquals("Call not connected", lines?.main)
        assertEquals("SIP 486", lines?.small)
        assertFalse("code must not repeat as main", lines?.main == lines?.small)

        assertTrue(
            "card must render the small code line behind a null guard (once)",
            cardSource.contains("small?.let") || cardSource.contains("small != null")
        )
        assertFalse(
            "card must not invent wording outside the landed pair",
            cardSource.contains("Call failed (code")
        )
    }

    @Test
    fun nonFailedRow_noReasonEntry_noFalseWarning() {
        // Non-failed row data (no captured cause chain): the row keeps nulls and
        // the card must emit no Reason entry at all.
        val lines = rowLines(null, CallTransportType.SIP)
        assertNull(lines)
        assertTrue(
            "card must gate the reason pair on the captured cause chain",
            cardSource.contains("failureFields?.let") || cardSource.contains("failureFields == null")
        )
        // A FAILED-direction row without a capture keeps the entry absent too.
        assertTrue(
            "gate must not key on direction alone",
            cardSource.contains("failureFields")
        )
    }

    @Test
    fun cellularFailedRow_pairUsesCellularWordingFromSameSource() {
        val fields = CallFailureFields(telecomCode = 5, telecomLabel = "Number unobtainable")
        val lines = rowLines(fields, CallTransportType.CELLULAR)
        assertEquals("Number unobtainable", lines?.main)
        assertEquals("code 5", lines?.small)
        assertTrue(
            "card must pass the record transport through to the pair source",
            cardSource.contains("record.transportType")
        )
    }

    @Test
    fun contactCardCauseSectionPathUntouched() {
        // The contact card's raw cause chain section keeps its own wiring; this
        // fix must not move or break it.
        assertTrue(
            "contact card must keep its cause section title",
            contactSource.contains("cause_section_title")
        )
        assertTrue(
            "contact card must keep its own pair source",
            contactSource.contains("CallFailureDisplay.lines(")
        )
    }
}
