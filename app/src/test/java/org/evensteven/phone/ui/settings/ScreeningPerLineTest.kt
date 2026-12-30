package org.evensteven.phone.ui.settings

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreeningPerLineTest {
    private val all = ScreeningActions.ALL_LINES
    private val none = ScreeningActions()

    private fun chosen(line: String, rule: CallRule, actions: ScreeningActions) =
        actionOptions(line, rule, actions, sdk = 36).single { it.selected }.action

    private fun offered(line: String, rule: CallRule, actions: ScreeningActions = none, sdk: Int = 36) =
        actionOptions(line, rule, actions, sdk).map { it.action }

    @Test
    fun `all lines offer every action and show what applies without a choice`() {
        assertEquals(CallAction.entries.toList(), offered(all, CallRule.HIDDEN))
        assertEquals(CallAction.WARN, chosen(all, CallRule.HIDDEN, none))
        assertEquals(CallAction.OFF, chosen(all, CallRule.NOT_CONTACT, none))
    }

    @Test
    fun `a line follows all lines until it has its own choice`() {
        assertEquals(listOf(null) + CallAction.entries, offered("sim:1", CallRule.HIDDEN))
        assertEquals(null, chosen("sim:1", CallRule.HIDDEN, none.with(all, CallRule.HIDDEN, CallAction.REJECT)))
        assertEquals(CallAction.TONE, chosen("sip:a", CallRule.HIDDEN, none.with("sip:a", CallRule.HIDDEN, CallAction.TONE)))
    }

    @Test
    fun `not in contacts on a SIP line does not claim to follow all lines`() {
        val refusing = none.with(all, CallRule.NOT_CONTACT, CallAction.REJECT)
        assertEquals(CallAction.entries.toList(), offered("sip:a", CallRule.NOT_CONTACT, refusing))
        assertEquals(CallAction.OFF, chosen("sip:a", CallRule.NOT_CONTACT, refusing))
        assertEquals(null, chosen("sim:1", CallRule.NOT_CONTACT, refusing))
    }

    @Test
    fun `silence is not offered for a SIM before Android 10, but a stored choice stays visible`() {
        assertFalse(offered("sim:1", CallRule.HIDDEN, sdk = 28).any { it?.isSilent == true })
        assertTrue(CallAction.SILENT in offered("sip:a", CallRule.HIDDEN, sdk = 28))
        val stored = none.with("sim:1", CallRule.HIDDEN, CallAction.SILENT)
        assertTrue(CallAction.SILENT in offered("sim:1", CallRule.HIDDEN, stored, sdk = 28))
    }

    @Test
    fun `the lookup row is only for leaving a line out while the main switch is on`() {
        assertTrue(LOOKUP_RULE in perLineRules(emptyList()))
        val on = none.withLookup(true)
        assertFalse(lookupRowShown("sim:1", none))
        assertTrue(lookupRowShown("sim:1", on))
        assertFalse(lookupRowShown(all, on))
        assertFalse(lookupRowShown("sim-slot:0", on))
        assertEquals(listOf(null, CallAction.OFF), offered("sim:1", LOOKUP_RULE, on))
        assertEquals(null, chosen("sim:1", LOOKUP_RULE, on))
    }

    @Test
    fun `the question names the lines only when two or more can look up`() {
        assertFalse(severalLookupLines(listOf("sim:1")))
        assertFalse(severalLookupLines(listOf("sim:1", "sim-slot:1")))
        assertTrue(severalLookupLines(listOf("sim:1", "sip:a")))
    }

    @Test
    fun `the main switch starts every line afresh and only the switch does`() {
        fun sends(actions: ScreeningActions) = listOf("sim:1", "sip:a").map { actions.mayLookUp(it, LOOKUP_RULE) }
        val on = none.with("sim:1", CallRule.HIDDEN, CallAction.REJECT).withLookup(true)
        assertEquals(listOf(true, true), sends(on))
        val oneOut = on.with("sip:a", LOOKUP_RULE, CallAction.OFF)
        assertEquals(listOf(true, false), sends(oneOut))
        // After an app restart the choices are read back from their stored text.
        assertEquals(listOf(true, false), sends(ScreeningActions.decode(oneOut.encode())))
        val off = oneOut.withLookup(false)
        assertEquals(listOf(false, false), sends(off))
        assertEquals(listOf(false, false), sends(ScreeningActions.decode(off.encode())))
        assertEquals(null, off.choices["sip:a"]?.get(LOOKUP_RULE))
        assertEquals(listOf(true, true), sends(off.withLookup(true)))
        // Also a "Don't look up" that was stored while the switch was off does not stay.
        assertEquals(listOf(true, true), sends(none.with("sip:a", LOOKUP_RULE, CallAction.OFF).withLookup(true)))
        assertEquals(CallAction.REJECT, off.actionFor("sim:1", CallRule.HIDDEN))
    }

    @Test
    fun `changing the countries keeps the action chosen for them`() {
        fun choice(vararg countries: String) = CountryChoice(countries.toSet(), false, emptySet())
        val refusing = ScreeningConfig(enabled = true).withCountries(choice("CA"))
        assertEquals(CallAction.REJECT, refusing.actions.actionFor(all, CallRule.COUNTRY))
        val warning = refusing.copy(actions = refusing.actions.with(all, CallRule.COUNTRY, CallAction.WARN))
        val more = warning.withCountries(choice("CA", "US"))
        assertEquals(setOf("CA", "US"), more.allowedCountries)
        assertEquals(CallAction.WARN, more.actions.actionFor(all, CallRule.COUNTRY))
        val everywhere = refusing.withCountries(CountryChoice(CallerCountry.all, false, emptySet()))
        assertEquals(CallAction.OFF, everywhere.actions.actionFor(all, CallRule.COUNTRY))
    }

    @Test
    fun `every spam list is a row with all actions`() {
        val list = ScreeningList(CallRule.spamList("a1"), "Mine")
        assertTrue(list.rule in perLineRules(listOf(list)))
        assertEquals(CallAction.entries.toList(), offered(all, list.rule))
        assertEquals(CallAction.WARN, chosen(all, list.rule, none))
        assertEquals(listOf(null) + CallAction.entries, offered("sip:a", list.rule))
    }
}
