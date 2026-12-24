package org.evensteven.phone.ui.settings

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Consent-control logic pins (ES-PEI23 consent UI slice): choice resolution,
 * the write contract through [ScreeningActions.with], the well-formed line-key
 * gate that decides which lines get controls, and the inherit reset.
 */
class ConsentLookupLogicTest {

    private val lookup = CallRule.lookup("scamcallcheck")
    private val fresh = ScreeningActions()

    @Test
    fun `fresh install shows OFF everywhere and never sends`() {
        assertEquals(CallAction.OFF, allLinesLookupChoice(fresh))
        assertEquals(CallAction.OFF, effectiveLineLookup(fresh, "sim:1"))
        assertFalse(fresh.mayLookUp("sim:1", lookup))
        assertEquals(CallAction.OFF, fresh.actionFor("sim:1", lookup))
    }

    @Test
    fun `all lines Warn inherits to every line without its own cell`() {
        val allWarn = withAllLinesLookupChoice(fresh, CallAction.WARN)
        assertEquals(CallAction.WARN, allLinesLookupChoice(allWarn))
        assertEquals(CallAction.WARN, effectiveLineLookup(allWarn, "sim:9"))
        assertEquals(CallAction.WARN, effectiveLineLookup(allWarn, "sip:office"))
        assertTrue(allWarn.mayLookUp("sim:9", lookup))
        // The all cell itself is WARN, never stricter: the choice UI offers is capped.
        assertEquals(CallAction.WARN, allWarn.choices[ScreeningActions.ALL_LINES]?.get(lookup))
    }

    @Test
    fun `all lines Off stays OFF even under a stricter write nobody can make`() {
        val allOff = withAllLinesLookupChoice(fresh, CallAction.OFF)
        assertEquals(CallAction.OFF, allLinesLookupChoice(allOff))
        assertFalse(allOff.mayLookUp("sim:1", lookup))
    }

    @Test
    fun `a line's own Warn override wins over all lines Off`() {
        val base = withAllLinesLookupChoice(fresh, CallAction.OFF)
        val overridden = withLineLookupChoice(base, "sip:office", CallAction.WARN)
        assertEquals(CallAction.WARN, effectiveLineLookup(overridden, "sip:office"))
        assertEquals(LineLookupSummary.WARN, lineLookupSummary(overridden, "sip:office"))
        assertTrue(overridden.mayLookUp("sip:office", lookup))
        // Other lines still inherit all lines Off.
        assertEquals(CallAction.OFF, effectiveLineLookup(overridden, "sim:1"))
        assertFalse(overridden.mayLookUp("sim:1", lookup))
    }

    @Test
    fun `a line's own Off override keeps never-send even under all lines Warn`() {
        val base = withAllLinesLookupChoice(fresh, CallAction.WARN)
        val overridden = withLineLookupChoice(base, "sim:2", CallAction.OFF)
        assertEquals(CallAction.OFF, effectiveLineLookup(overridden, "sim:2"))
        assertEquals(LineLookupSummary.OFF, lineLookupSummary(overridden, "sim:2"))
        assertFalse(overridden.mayLookUp("sim:2", lookup))
        // Unknown/malformed never sends even under All Warn (gate before mayLookUp).
        assertEquals(CallAction.WARN, effectiveLineLookup(overridden, "sim:3"))
        assertTrue(overridden.mayLookUp("sim:3", lookup))
    }

    @Test
    fun `Same as all lines reset unsets the cell and inherits again`() {
        val base = withAllLinesLookupChoice(fresh, CallAction.WARN)
        val overridden = withLineLookupChoice(base, "sim:2", CallAction.OFF)
        assertEquals(LineLookupSummary.OFF, lineLookupSummary(overridden, "sim:2"))
        val reset = withLineLookupChoice(overridden, "sim:2", null)
        assertNull(lineLookupOverride(reset, "sim:2"))
        assertEquals(LineLookupSummary.INHERIT, lineLookupSummary(reset, "sim:2"))
        assertEquals(CallAction.WARN, effectiveLineLookup(reset, "sim:2"))
        assertTrue(reset.mayLookUp("sim:2", lookup))
        // Removing the last cell of a line drops the line from choices entirely.
        assertFalse(reset.choices.containsKey("sim:2"))
    }

    @Test
    fun `precedence line cell then all cell then default OFF`() {
        val base = withLineLookupChoice(fresh, "sim:1", CallAction.WARN)
        assertEquals(CallAction.WARN, effectiveLineLookup(base, "sim:1"))
        val allOff = withAllLinesLookupChoice(base, CallAction.OFF)
        assertEquals(CallAction.WARN, effectiveLineLookup(allOff, "sim:1"))
        val plain = fresh
        assertEquals(CallAction.OFF, effectiveLineLookup(plain, "sim:1"))
        assertEquals(CallAction.OFF, effectiveLineLookup(plain, "missing"))
    }

    @Test
    fun `editor choices map the store and the reset`() {
        val allWarn = withAllLinesLookupChoice(fresh, CallAction.WARN)
        assertEquals(LineLookupEditorChoice.SameAsAllLines, editorChoiceFor(allWarn, "sim:1"))
        val off = withLineLookupChoice(allWarn, "sim:1", CallAction.OFF)
        assertEquals(LineLookupEditorChoice.Off, editorChoiceFor(off, "sim:1"))
        val warn = withLineLookupChoice(allWarn, "sim:1", CallAction.WARN)
        assertEquals(LineLookupEditorChoice.Warn, editorChoiceFor(warn, "sim:1"))
        val reset = withLineLookupChoice(warn, "sim:1", null)
        assertEquals(LineLookupEditorChoice.SameAsAllLines, editorChoiceFor(reset, "sim:1"))
        assertEquals(CallAction.OFF, LineLookupEditorChoice.Off.actionOrNull())
        assertEquals(CallAction.WARN, LineLookupEditorChoice.Warn.actionOrNull())
        assertNull(LineLookupEditorChoice.SameAsAllLines.actionOrNull())
    }

    @Test
    fun `choices survive encode decode roundtrip through the store shape`() {
        val stored = fresh
            .let { withAllLinesLookupChoice(it, CallAction.WARN) }
            .let { withLineLookupChoice(it, "sim:2", CallAction.OFF) }
        val decoded = ScreeningActions.decode(stored.encode())
        assertEquals(CallAction.WARN, allLinesLookupChoice(decoded))
        assertEquals(CallAction.OFF, effectiveLineLookup(decoded, "sim:2"))
        assertFalse(decoded.mayLookUp("sim:2", lookup))
        assertTrue(decoded.mayLookUp("sim:3", lookup))
    }

    @Test
    fun `unparsable rows drop fail-closed to default OFF`() {
        val decoded = ScreeningActions.decode("sim:1\tlookup:scamcallcheck\texplode\nrubbish")
        assertEquals(CallAction.OFF, effectiveLineLookup(decoded, "sim:1"))
        assertFalse(decoded.mayLookUp("sim:1", lookup))
    }

    @Test
    fun `well-formed line keys get controls`() {
        assertTrue(lineKeyWellFormed("sim:1"))
        assertTrue(lineKeyWellFormed("sim:0"))
        assertFalse(lineKeyWellFormed("sim-slot:0")) // slot keys never resolve consent
        assertFalse(lineKeyWellFormed("sim-slot:12"))
        assertTrue(lineKeyWellFormed("sim-handle:abc._-9"))
        assertTrue(lineKeyWellFormed("sip:acc-1"))
        assertTrue(lineKeyWellFormed("sip:a.b_c-d"))
        assertTrue(lineKeyWellFormed("sip:-"))
    }

    @Test
    fun `unknown and malformed line keys never get controls per kind`() {
        val bad = listOf(
            null, "", " ", "all", "ALL", "weird-line-key", "../admin", "12", "@",
            "sip:", "sim:", "sim-slot:", "sim-handle:",
            "sip:/../evil", "sim:unknown", "sim:1 extra", "sip:acc id",
            "sim:-1", "sim:bogus", "sim:007", "sim:01", "sim-slot:-2", "sim-slot:x",
            "sim-handle:", "sim:1.5", "sim:+1", "sip:acc id"
        )
        bad.forEach { assertFalse("expected no control for $it", lineKeyWellFormed(it)) }
    }
}
