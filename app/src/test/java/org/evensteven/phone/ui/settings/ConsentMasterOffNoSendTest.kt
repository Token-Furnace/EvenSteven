package org.evensteven.phone.ui.settings

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Master-off no-send precedence pins (ES-PEI23 consent UI slice). The contract:
 * consent matters only while calls screening is enabled (the master gate);
 * resolution master off -> line cell -> all cell -> default OFF; unknown or
 * malformed line keys never send, even under All Warn. These pin the
 * UI/store boundary exactly as the engine consumes it: mayLookUp over the
 * store cells, gated by the master [ScreeningConfig.enabled] first and by
 * the well-formed line-key gate before any cell is read.
 */
class ConsentMasterOffNoSendTest {

    private val lookup = CallRule.lookup("scamcallcheck")

    private fun maySend(config: ScreeningConfig, line: String?): Boolean =
        config.enabled && lineKeyWellFormed(line) && config.actions.mayLookUp(line, lookup)

    @Test
    fun `master screening OFF never sends even when a per-line cell says lookup`() {
        val config = ScreeningConfig(
            enabled = false,
            actions = ScreeningActions()
                .let { withLineLookupChoice(it, "sim:1", CallAction.WARN) }
                .let { withAllLinesLookupChoice(it, CallAction.WARN) }
        )
        assertFalse(maySend(config, "sim:1"))
        assertFalse(config.actions.mayLookUp("sim:1", lookup) && config.enabled)
    }

    @Test
    fun `master screening ON sends only when the resolved cell allows and the line is well formed`() {
        val off = ScreeningConfig(enabled = true)
        assertFalse(maySend(off, "sim:1"))
        val lineWarn = ScreeningConfig(
            enabled = true,
            actions = withLineLookupChoice(ScreeningActions(), "sim:1", CallAction.WARN)
        )
        assertTrue(maySend(lineWarn, "sim:1"))
        val allWarn = ScreeningConfig(
            enabled = true,
            actions = withAllLinesLookupChoice(ScreeningActions(), CallAction.WARN)
        )
        assertTrue(maySend(allWarn, "sim:2"))
        val lineOffUnderAllWarn = ScreeningConfig(
            enabled = true,
            actions = withAllLinesLookupChoice(
                withLineLookupChoice(ScreeningActions(), "sim:2", CallAction.OFF),
                CallAction.WARN
            )
        )
        assertFalse(maySend(lineOffUnderAllWarn, "sim:2"))
    }

    @Test
    fun `unknown and malformed line keys never send even under All Warn with master on`() {
        val allWarn = ScreeningConfig(
            enabled = true,
            actions = withAllLinesLookupChoice(ScreeningActions(), CallAction.WARN)
        )
        val bad = listOf(null, "", "sim:unknown", "sim:-1", "sim:bogus", "sim:007", "sim-slot:x",
            "sip:", "weird-line-key", "all", "sim:1 extra")
        bad.forEach { assertFalse("must never send for $it", maySend(allWarn, it)) }
        // A well-formed line under the same All Warn does send.
        assertTrue(maySend(allWarn, "sim:3"))
    }

    @Test
    fun `resolution master off line cell all cell default OFF`() {
        val masterOff = ScreeningConfig(
            enabled = false,
            actions = withLineLookupChoice(
                withAllLinesLookupChoice(ScreeningActions(), CallAction.WARN),
                "sim:1", CallAction.WARN
            )
        )
        assertFalse(maySend(masterOff, "sim:1"))
        val masterOnNoCells = ScreeningConfig(enabled = true)
        assertFalse(maySend(masterOnNoCells, "sim:1"))
    }
}
