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
    fun `while the SIMs cannot be read every SIM with a choice counts`() {
        assertEquals(listOf("sim:1", "all"), actions.possibleSimLines(emptyList()).toList())
        assertEquals(listOf("sim:2"), actions.possibleSimLines(listOf("sim:2")).toList())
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
    fun `a lookup needs warn on the line or on all lines, and a known line`() {
        val on = ScreeningActions()
            .with(ScreeningActions.ALL_LINES, lookup, CallAction.WARN)
            .with("sim:2", lookup, CallAction.OFF)
        assertEquals(CallAction.WARN, on.actionFor("sim:1", lookup))
        assertEquals(
            listOf(true, false, false, false),
            listOf("sim:1", "sim:2", null, "sim:unknown").map { on.mayLookUp(it, lookup) },
        )
        assertEquals(true, ScreeningActions().with("sim:1", lookup, CallAction.WARN).mayLookUp("sim:1", lookup))
        assertEquals(false, ScreeningActions().mayLookUp("sim:1", lookup))
        assertEquals(false, on.mayLookUp("sim:1", CallRule.HIDDEN))
    }

    @Test
    fun `any stored lookup choice but warn sends nothing, on the line and on all lines`() {
        for (action in CallAction.entries - CallAction.WARN) {
            val everywhere = ScreeningActions.decode("all\tlookup:scamcallcheck\t${action.key}")
            assertEquals(action.key, CallAction.OFF, everywhere.actionFor("sim:1", lookup))
            assertEquals(action.key, false, everywhere.mayLookUp("sim:1", lookup))
            val line = ScreeningActions.decode("all\tlookup:scamcallcheck\twarn\nsim:1\tlookup:scamcallcheck\t${action.key}")
            assertEquals(action.key, false, line.mayLookUp("sim:1", lookup))
            assertEquals(action.key, true, line.mayLookUp("sim:2", lookup))
        }
    }

    @Test
    fun `an unreadable lookup choice is off for its line and never follows all lines`() {
        val broken = listOf(
            "sim:1\tlookup:scamcallcheck\texplode",
            "sim:1\tlookup:scamcallcheck\tWARN",
            "sim:1\tlookup:scamcallcheck\twarn ",
            "sim:1\tlookup:scamcallcheck\t",
            "sim:1\tlookup:scamcallcheck",
            "sim:1\tlookup:scamcallcheck\twarn\textra",
            " sim:1\tlookup:scamcallcheck \toff",
            "sim:1\tlookup:scamcallcheck\toff\nsim:1\tlookup:scamcallcheck\twarn",
            "sim:1\tLookup:scamcallcheck\toff",
            "sim:1\tlokup:scamcallcheck\toff",
            "sim:1\tlookup:scamcal",
            "sim:1",
        )
        for (row in broken) {
            val read = ScreeningActions.decode("all\tlookup:scamcallcheck\twarn\n$row")
            assertEquals(row, false, read.mayLookUp("sim:1", lookup))
            assertEquals(row, true, read.mayLookUp("sim:2", lookup))
            assertEquals(row, false, ScreeningActions.decode(read.encode()).mayLookUp("sim:1", lookup))
        }
        assertEquals(false, ScreeningActions.decode("all\tlookup:scamcallcheck\t?").mayLookUp("sim:1", lookup))
    }

    @Test
    fun `a row without a readable line switches lookups off but keeps the other choices`() {
        for (row in listOf("rubbish", "Sim:1\tlookup:scamcallcheck\toff", "sim:x1\tlookup:scamcallcheck\toff", "sim:1 lookup:scamcallcheck off", "\tlookup:scamcallcheck\toff")) {
            val read = ScreeningActions.decode("all\tlookup:scamcallcheck\twarn\n$row\nsim:1\thidden\treject")
            assertEquals(row, false, read.mayLookUp("sim:1", lookup))
            assertEquals(row, false, read.mayLookUp("sim:2", lookup))
            assertEquals(row, CallAction.REJECT, read.actionFor("sim:1", CallRule.HIDDEN))
        }
    }

    @Test
    fun `a damaged row does not start to reject calls`() {
        for (row in listOf(" sim:1\thidden\treject", "sim:1\thidden \treject", "sim:1\thidden\treject ")) {
            assertEquals(row, CallAction.WARN, ScreeningActions.decode(row).actionFor("sim:1", CallRule.HIDDEN))
        }
    }

    @Test
    fun `a lookup can be chosen again after a damaged row`() {
        val again = ScreeningActions.decode("all\tlookup:scamcallcheck\twarn\nsim:1\tLookup:x\toff")
            .with("sim:1", lookup, CallAction.WARN)
        assertEquals(true, ScreeningActions.decode(again.encode()).mayLookUp("sim:1", lookup))
    }
}
