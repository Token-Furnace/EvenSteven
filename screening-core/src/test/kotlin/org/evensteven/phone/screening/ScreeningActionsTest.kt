package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreeningActionsTest {
    private val list = CallRule.spamList("a1")
    private val lookup = CallRule.lookup("scamcallcheck")
    private val actions = ScreeningActions()
        .with(ScreeningActions.ALL_LINES, CallRule.HIDDEN, CallAction.SILENT)
        .with("sim:1", CallRule.HIDDEN, CallAction.REJECT)
        .with("sip:office", list, CallAction.OFF)

    @Test
    fun `a fresh install warns but neither looks up callers nor marks everyone unsaved`() {
        val fresh = ScreeningActions()
        assertEquals(CallAction.WARN, fresh.actionFor("sim:1", CallRule.COUNTRY))
        assertEquals(CallAction.WARN, fresh.actionFor("sim:1", list))
        assertEquals(CallAction.OFF, fresh.actionFor("sim:1", lookup))
        assertEquals(CallAction.OFF, fresh.actionFor("sim:1", CallRule.NOT_CONTACT))
    }

    @Test
    fun `a line's own choice wins over all lines, which wins over the default`() {
        assertEquals(CallAction.REJECT, actions.actionFor("sim:1", CallRule.HIDDEN))
        assertEquals(CallAction.SILENT, actions.actionFor("sim:2", CallRule.HIDDEN))
        assertEquals(CallAction.SILENT, actions.actionFor(null, CallRule.HIDDEN))
        assertEquals(CallAction.OFF, actions.actionFor("sip:office", list))
    }

    @Test
    fun `the strictest matching rule decides`() {
        assertEquals(CallAction.REJECT, actions.actionFor("sim:1", listOf(list, CallRule.HIDDEN)))
        assertEquals(CallAction.OFF, actions.actionFor("sim:1", emptyList()))
    }

    @Test
    fun `an unknown SIM gets the mildest action of all SIMs`() {
        assertEquals(CallAction.SILENT, actions.actionForAnyOf(listOf("sim:1", "sim:2"), listOf(CallRule.HIDDEN)))
        assertEquals(CallAction.REJECT, actions.actionForAnyOf(listOf("sim:1"), listOf(CallRule.HIDDEN)))
        assertEquals(CallAction.SILENT, actions.actionForAnyOf(emptyList(), listOf(CallRule.HIDDEN)))
    }

    @Test
    fun `clearing a line's choice follows all lines again`() {
        assertEquals(CallAction.SILENT, actions.with("sim:1", CallRule.HIDDEN, null).actionFor("sim:1", CallRule.HIDDEN))
    }

    @Test
    fun `choices survive saving, and unreadable rows fall back to the default`() {
        assertEquals(actions, ScreeningActions.decode(actions.encode()))
        assertEquals(ScreeningActions(), ScreeningActions.decode(null))
        assertEquals(ScreeningActions(), ScreeningActions.decode("sim:1\thidden\texplode\nrubbish"))
    }

    @Test
    fun `an online lookup only warns, and nothing is sent for an unknown or switched-off line`() {
        val on = ScreeningActions()
            .with(ScreeningActions.ALL_LINES, lookup, CallAction.REJECT)
            .with("sim:2", lookup, CallAction.OFF)
        assertEquals(CallAction.WARN, on.actionFor("sim:1", lookup))
        assertEquals(
            listOf(true, false, false),
            listOf("sim:1", "sim:2", null).map { on.mayLookUp(it, lookup) },
        )
        assertEquals(false, ScreeningActions().mayLookUp("sim:1", lookup))
    }
}
