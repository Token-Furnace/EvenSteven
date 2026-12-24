package org.evensteven.phone.scamcheck

import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.scamcallcheck.ScamCallCheckLineConsent
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ES-PEI23 consent seam against the owner store contract
 * ScreeningConfig.actions.mayLookUp (claude-screening per-line Calls):
 * ENABLED only for a well-formed line with an explicit WARN (line cell or all
 * lines) while calls screening is enabled; unknown/malformed identities,
 * unresolved handle/slot fallback, physical-slot keys and unclear/OFF consent
 * never send (fail-closed), including all-lines Warn for an unknown line or
 * slot sentinel (obs4 repair: consent keyed per line, never physical slot).
 * No debug override, no testOverride in any prod path.
 */
class ScamCallCheckLineConsentTest {

    private fun config(
        enabled: Boolean = true,
        line: String? = null,
        action: CallAction? = null,
        all: CallAction? = null,
    ): ScreeningConfig {
        var actions = ScreeningActions()
        if (all != null) actions = actions.with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), all)
        if (line != null && action != null) actions = actions.with(line, CallRule.lookup("scamcallcheck"), action)
        return ScreeningConfig(enabled = enabled, actions = actions)
    }

    private fun enabled(lineKey: String?, cfg: ScreeningConfig) =
        ScamCallCheckLineConsent.forLine(lineKey, cfg) == LineLookupConsent.ENABLED

    @Test fun `explicit warn on the line sends`() {
        val cfg = config(line = "sim:1", action = CallAction.WARN)
        assert(enabled("sim:1", cfg))
    }

    @Test fun `all lines warn sends for a line without its own cell`() {
        val cfg = config(all = CallAction.WARN)
        assert(enabled("sim:1", cfg))
        assert(enabled("sip:acc-1", cfg))
    }

    @Test fun `line off under all lines warn never sends`() {
        val cfg = config(line = "sim:1", action = CallAction.OFF, all = CallAction.WARN)
        assert(!enabled("sim:1", cfg))
    }

    @Test fun `master off no send even explicit warn`() {
        val cfg = config(enabled = false, line = "sim:1", action = CallAction.WARN)
        assert(!enabled("sim:1", cfg))
        val cfgAll = config(enabled = false, all = CallAction.WARN)
        assert(!enabled("sim:1", cfgAll))
    }

    @Test fun `lookup default off never sends`() {
        val cfg = config()
        assert(!enabled("sim:1", cfg))
        assert(!enabled("sip:acc-1", cfg))
    }

    @Test fun `unknown sentinel fail closed even all lines warn`() {
        val cfg = config(all = CallAction.WARN)
        assert(!enabled(RingAccountKeys.SIM_UNKNOWN, cfg))
        assert(!enabled("sim:unknown", cfg))
        assert(!enabled(null, cfg))
    }

    @Test fun `malformed and unknown identities never send per class`() {
        val cfg = config(all = CallAction.WARN, line = "sim:9", action = CallAction.WARN)
        val classes = listOf(
            null, "", " ", "all", "ALL", "weird-line-key", "../admin", "sip:", "sim:", "sim-slot:",
            "sim-handle:", "sip:/../evil", RingAccountKeys.SIM_UNKNOWN,
            "sim:1 extra", "sip:acc id", "12", "@", "sim:-1", "sim:bogus", "sim:007",
            "sim-slot:-2", "sim-slot:x", "sim-handle:", "screening",
        )
        classes.forEach { assert(!enabled(it, cfg)) }
    }

    @Test fun `sip dash account well formed mirror true under all lines warn`() {
        val cfg = config(all = CallAction.WARN)
        assert(enabled("sip:-", cfg)) // engine gate: r nonempty alnum/._- includes '-'
    }

    @Test fun `bogus non canonical sim never sends`() {
        val cfg = config(all = CallAction.WARN)
        assert(!enabled("sim:-1", cfg))
        assert(!enabled("sim:007", cfg))
        assert(!enabled("sim-slot:0", cfg)) // physical slot never a consent line (obs4 repair)
    }

    @Test fun `a slot cell never sends even explicit warn`() {
        val cfg = config(line = "sim-slot:0", action = CallAction.WARN, all = CallAction.OFF)
        assert(!enabled("sim-slot:0", cfg))
        assertNull(ScamCallCheckLineConsent.forLine("sim-slot:0", cfg))
        // The same cell under the SIM's own handle line would send; the slot
        // alias must not transfer it to whichever SIM sits in the slot.
        val handleCfg = config(line = "sim-handle:hA", action = CallAction.WARN, all = CallAction.OFF)
        assert(enabled("sim-handle:hA", handleCfg))
        assert(!enabled("sim-handle:hB", handleCfg))
    }

    @Test fun `lookup capped at warn never sends other actions`() {
        val cfg = config(line = "sim:1", action = CallAction.TONE)
        assert(!enabled("sim:1", cfg))
        val cfgReject = config(line = "sim:1", action = CallAction.REJECT)
        assert(!enabled("sim:1", cfgReject))
    }

    @Test fun `owner store absent fails closed`() {
        assertNull(ScamCallCheckLineConsent.forLine("sim:1", null))
        assertNull(ScamCallCheckLineConsent.forLine("sip:acc-1", null))
    }

    @Test fun `handle slot fallback unresolved never sends`() {
        val cfg = config(all = CallAction.WARN)
        // unresolved fallback resolves to the unknown sentinel; excluded by contract
        assert(!enabled(RingAccountKeys.sim(null, null, null), cfg))
        assert(!enabled(RingAccountKeys.sim(null, null, ""), cfg))
    }
}
