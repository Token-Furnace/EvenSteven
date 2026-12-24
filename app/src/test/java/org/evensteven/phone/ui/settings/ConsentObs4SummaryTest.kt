package org.evensteven.phone.ui.settings

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ES-PEI23 obs4 repair pins: a corrupt consent cell (anything but Off/Warn,
 * which this UI never writes but a damaged backup can carry) behaves
 * fail-closed OFF, and the per-line summary and editor must say OFF too -
 * never "Same as all lines" while the line never sends (review #1180 residual:
 * confusing post-restore only).
 */
class ConsentObs4SummaryTest {

    private val lookup = CallRule.lookup("scamcallcheck")

    @Test fun `corrupt line cell summary OFF matches fail-closed behaviour even under all lines Warn`() {
        val actions = ScreeningActions()
            .with(ScreeningActions.ALL_LINES, lookup, CallAction.WARN)
            .with("sim:1", lookup, CallAction.TONE)
        assertEquals(CallAction.OFF, effectiveLineLookup(actions, "sim:1"))
        assertEquals(LineLookupSummary.OFF, lineLookupSummary(actions, "sim:1"))
        assertEquals(LineLookupEditorChoice.Off, editorChoiceFor(actions, "sim:1"))
    }

    @Test fun `corrupt line cell survives decode and still summarises OFF`() {
        val decoded = ScreeningActions.decode("sim:1\tlookup:scamcallcheck\ttone\nall\tlookup:scamcallcheck\twarn")
        assertEquals(CallAction.OFF, effectiveLineLookup(decoded, "sim:1"))
        assertEquals(LineLookupSummary.OFF, lineLookupSummary(decoded, "sim:1"))
        assertEquals(LineLookupEditorChoice.Off, editorChoiceFor(decoded, "sim:1"))
        // The neighbouring line without a cell still inherits all-lines Warn.
        assertEquals(LineLookupSummary.INHERIT, lineLookupSummary(decoded, "sim:2"))
        assertEquals(CallAction.WARN, effectiveLineLookup(decoded, "sim:2"))
    }

    @Test fun `clean cells keep Off Warn and inherit summaries`() {
        val actions = ScreeningActions()
            .with(ScreeningActions.ALL_LINES, lookup, CallAction.WARN)
            .with("sim:1", lookup, CallAction.OFF)
            .with("sim:2", lookup, CallAction.WARN)
        assertEquals(LineLookupSummary.OFF, lineLookupSummary(actions, "sim:1"))
        assertEquals(LineLookupSummary.WARN, lineLookupSummary(actions, "sim:2"))
        assertEquals(LineLookupSummary.INHERIT, lineLookupSummary(actions, "sim:3"))
        assertEquals(LineLookupEditorChoice.Off, editorChoiceFor(actions, "sim:1"))
        assertEquals(LineLookupEditorChoice.Warn, editorChoiceFor(actions, "sim:2"))
        assertEquals(LineLookupEditorChoice.SameAsAllLines, editorChoiceFor(actions, "sim:3"))
    }
}
