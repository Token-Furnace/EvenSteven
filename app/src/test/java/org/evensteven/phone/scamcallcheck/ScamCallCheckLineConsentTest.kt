package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Per-line consent fail-closed pins: ENABLED only with screening and lookup
 * enabled for an eligible line; OFF/unknown/null/malformed
 * and physical-slot keys never send (null). No debug override exists.
 */
class ScamCallCheckLineConsentTest {

    private val lookup = CallRule.lookup("scamcallcheck")

    private fun warn(vararg lines: String): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = lines.fold(ScreeningActions()) { a, l -> a.with(l, lookup, CallAction.WARN) },
    )

    @Test
    fun lineChoicesCannotEnableLookupWhenTheMainSwitchIsOff() {
        for (line in listOf("sim:1", "sip:acct-1", "sim-handle:abc-1")) {
            val stale = warn(line)
            assertNull(ScamCallCheckLineConsent.forLine(line, stale))
            val off = stale.actions.with(ScreeningActions.ALL_LINES, lookup, CallAction.OFF)
            assertNull(ScamCallCheckLineConsent.forLine(line, stale.copy(actions = off)))
            assertEquals(LineLookupConsent.ENABLED, ScamCallCheckLineConsent.forLine(line, warn(ScreeningActions.ALL_LINES)))
        }
    }

    @Test
    fun offUnknownNullMasterOffFailClosedNullNeverSend() {
        assertNull(ScamCallCheckLineConsent.forLine("sim:1", warn(ScreeningActions.ALL_LINES).copy(enabled = false)))
        assertNull(ScamCallCheckLineConsent.forLine("sim:1", ScreeningConfig(enabled = true, actions = ScreeningActions())))
        assertNull(ScamCallCheckLineConsent.forLine("sim:1", null))
        assertNull(ScamCallCheckLineConsent.forLine(null, warn(ScreeningActions.ALL_LINES)))
        assertNull(ScamCallCheckLineConsent.forLine("", warn(ScreeningActions.ALL_LINES)))
        assertNull(ScamCallCheckLineConsent.forLine("sim:1", warn("sim:2")))
        assertNull(ScamCallCheckLineConsent.forLine("sim:unknown", warn(ScreeningActions.ALL_LINES)))
        assertNull(ScamCallCheckLineConsent.forLine("sim:unknown-refused", warn(ScreeningActions.ALL_LINES)))
        assertNull(ScamCallCheckLineConsent.forLine("sip:unknown-refused", warn(ScreeningActions.ALL_LINES)))
    }

    @Test
    fun lookupWithoutExplicitWarnNeverSendsEvenAllLinesOtherAction() {
        val tone = ScreeningConfig(enabled = true, actions = ScreeningActions().with(ScreeningActions.ALL_LINES, lookup, CallAction.TONE))
        assertNull(ScamCallCheckLineConsent.forLine("sim:1", tone))
        val silent = ScreeningConfig(enabled = true, actions = ScreeningActions().with(ScreeningActions.ALL_LINES, lookup, CallAction.SILENT))
        assertNull(ScamCallCheckLineConsent.forLine("sim:1", silent))
        val reject = ScreeningConfig(enabled = true, actions = ScreeningActions().with(ScreeningActions.ALL_LINES, lookup, CallAction.REJECT))
        assertNull(ScamCallCheckLineConsent.forLine("sim:1", reject))
    }

    @Test
    fun physicalSlotKeyFailClosedWhateverStoreSays() {
        assertNull(ScamCallCheckLineConsent.forLine("sim-slot:1", warn(ScreeningActions.ALL_LINES, "sim-slot:1")))
        assertNull(ScamCallCheckLineConsent.forLine("sim-slot:1", warn(ScreeningActions.ALL_LINES)))
        assertNull(ScamCallCheckLineConsent.forLine("sim-slot:0", warn(ScreeningActions.ALL_LINES)))
        assertNull(ScamCallCheckLineConsent.forLine("sim-slot:", warn(ScreeningActions.ALL_LINES)))
    }

    @Test
    fun malformedLineIdentitiesFailClosedNull() {
        for (bad in listOf("sim:CANARY", "sim:-1", "sim:1x", "sip:", "sip:../admin", "../admin", "screening", "sim", "sip", "sim-handle:", "sim-handle:bad name", "sim:999999999999999999999")) {
            assertNull("bad line '$bad'", ScamCallCheckLineConsent.forLine(bad, warn(ScreeningActions.ALL_LINES)))
        }
    }

    @Test
    fun wellFormedSubscriptionHandleAndSipPassShape() {
        assertEquals(LineLookupConsent.ENABLED, ScamCallCheckLineConsent.forLine("sim:12", warn(ScreeningActions.ALL_LINES, "sim:12")))
        assertEquals(LineLookupConsent.ENABLED, ScamCallCheckLineConsent.forLine("sim-handle:a.b-c_d", warn(ScreeningActions.ALL_LINES, "sim-handle:a.b-c_d")))
        assertEquals(LineLookupConsent.ENABLED, ScamCallCheckLineConsent.forLine("sip:acct.1-2_3", warn(ScreeningActions.ALL_LINES, "sip:acct.1-2_3")))
        assertNull(ScamCallCheckLineConsent.forLine("sim:12", warn("sim-handle:a.b-c_d")))
    }
}
