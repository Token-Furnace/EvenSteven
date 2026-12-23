package org.evensteven.phone.scamcheck

import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ES-PEI23 sequence pins with the owner store consent landed: owner absent
 * fails closed (no gate, no burn, no transport); malformed/unknown identities
 * never consume the one-shot even under all-lines Warn; unknown sentinel
 * fail-closed incl all-lines Warn.
 */
class ScamCallCheckSequenceTest {

    private fun callerSaved(): ScamCallCheckCaller = ScamCallCheckCaller(
        number = "+12025550143",
        presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Saved("someone"),
    )

    private fun callerUnsaved(): ScamCallCheckCaller = ScamCallCheckCaller(
        number = "+12025550143",
        presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Unsaved,
        homeCountry = "US",
    )

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    @Test fun `owner absent fails closed no gate no burn no transport`() {
        ScamCallCheckLookups.start("call-seq-1", callerSaved(), null, lineKey = null)
        assertEquals(emptySet<String>(), ScamCallCheckLookups.startedIdentities("call-seq-1"))
        ScamCallCheckLookups.start("call-seq-1", callerSaved(), null, lineKey = "sim:1")
        assertEquals(emptySet<String>(), ScamCallCheckLookups.startedIdentities("call-seq-1"))
        ScamCallCheckLookups.endCall("call-seq-1")
        assertEquals(emptySet<String>(), ScamCallCheckLookups.startedIdentities("call-seq-1"))
    }

    @Test fun `malformed identities never consume under all lines warn`() {
        listOf("sim:-1", "sim:bogus", "sim:", "sim:007", "sim:1 extra", "", "  ", "garbage", "all", null, "sim:unknown")
            .forEach { bad -> ScamCallCheckLookups.start("call-seq-3", callerUnsaved(), warnAll(), lineKey = bad) }
        assertEquals(emptySet<String>(), ScamCallCheckLookups.startedIdentities("call-seq-3"))
        ScamCallCheckLookups.endCall("call-seq-3")
    }

    @Test fun `unknown sentinel fail closed incl all lines warn no burn`() {
        ScamCallCheckLookups.start("call-seq-4", callerUnsaved(), warnAll(), lineKey = "sim:unknown")
        assertEquals(emptySet<String>(), ScamCallCheckLookups.startedIdentities("call-seq-4"))
        ScamCallCheckLookups.endCall("call-seq-4")
    }

    @Test fun `master off no send even warn cell`() {
        val off = ScreeningConfig(
            enabled = false,
            actions = ScreeningActions().with("sim:1", CallRule.lookup("scamcallcheck"), CallAction.WARN),
        )
        ScamCallCheckLookups.start("call-seq-5", callerUnsaved(), off, lineKey = "sim:1")
        assertEquals(emptySet<String>(), ScamCallCheckLookups.startedIdentities("call-seq-5"))
        ScamCallCheckLookups.endCall("call-seq-5")
    }
}
