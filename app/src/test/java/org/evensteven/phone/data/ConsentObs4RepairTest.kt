package org.evensteven.phone.data

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 obs4 repair pins: consent keyed per line, never physical slot.
 * A slot key follows whichever SIM sits in the slot, so across SIM swaps the
 * previous SIM's consent cell would alias the next SIM's line. Consent lines
 * are the subscription id, else the SIM handle id; slot keys fail closed
 * everywhere (engine seam, UI list, restore remap), and a SIM swap keeps every
 * consent cell on its own SIM.
 */
class ConsentObs4RepairTest {

    private val lookup = CallRule.lookup("scamcallcheck")

    private fun actions(vararg rows: Triple<String, CallRule, CallAction>): ScreeningActions =
        rows.fold(ScreeningActions()) { acc, (line, rule, action) -> acc.with(line, rule, action) }

    // ---- restore remap keeps slot keys fail-closed ----

    @Test fun `restore remap drops an imported slot lookup cell fail-closed`() {
        val input = actions(
            Triple("sim-slot:0", lookup, CallAction.WARN),
            Triple("all", lookup, CallAction.OFF),
        )
        val out = remapSimLines(
            input, trustedSame = emptySet(), subRemap = emptyMap(),
            hereHandles = emptySet(), keepSimHandles = false, importedLines = input.choices.keys,
        )
        assertNull(out.choices["sim-slot:0"])
        assertFalse(out.mayLookUp("sim-slot:0", lookup))
        // The slot cell must never land on whichever SIM holds slot 0 here.
        assertFalse(out.mayLookUp("sim-handle:hB", lookup))
    }

    @Test fun `restore remap keeps a protected handle consent cell on this phone SIM handle`() {
        val input = actions(Triple("sim-handle:hA", lookup, CallAction.WARN))
        val out = remapSimLines(
            input, trustedSame = emptySet(), subRemap = emptyMap(),
            hereHandles = setOf("hA"), keepSimHandles = true, importedLines = input.choices.keys,
        )
        assertTrue(out.mayLookUp("sim-handle:hA", lookup))
        val foreign = remapSimLines(
            input, trustedSame = emptySet(), subRemap = emptyMap(),
            hereHandles = setOf("other"), keepSimHandles = true, importedLines = input.choices.keys,
        )
        assertFalse(foreign.mayLookUp("sim-handle:hA", lookup))
    }

    @Test fun `restore remap never remaps local consent cells the file never carried`() {
        val local = actions(Triple("sim-handle:hA", lookup, CallAction.WARN))
        val file = actions(Triple("sim-slot:1", lookup, CallAction.WARN))
        val combined = local + file
        val out = remapSimLines(
            combined, trustedSame = emptySet(), subRemap = emptyMap(),
            hereHandles = emptySet(), keepSimHandles = false,
            importedLines = file.choices.keys,
        )
        assertEquals(CallAction.WARN, out.actionFor("sim-handle:hA", lookup))
        assertNull(out.choices["sim-slot:1"])
    }

    // ---- SIM swap consent stays own line ----

    @Test fun `swapped SIMs keep their own consent cells never the slot`() {
        val cells = actions(
            Triple("sim-handle:hA", lookup, CallAction.WARN),
            Triple("sim-handle:hB", lookup, CallAction.OFF),
        )
        // SIMs swap slots; subscription ids unavailable the whole time, so the
        // consent lines are the handle ids and must not move with the slots.
        // A legacy slot cell Warn governs nobody through the store either way
        // the engine seam fails slot keys closed (ScamCallCheckLineConsentTest).
        val slotCell = cells.with("sim-slot:0", lookup, CallAction.WARN)
        assertTrue(slotCell.mayLookUp("sim-handle:hA", lookup))
        assertFalse(slotCell.mayLookUp("sim-handle:hB", lookup))
        assertTrue(slotCell.choices.containsKey("sim-slot:0"))
    }

    @Test fun `revocation on one SIM never crosses to the other SIM in the slot`() {
        val actions = ScreeningActions()
            .with("sim-handle:hA", lookup, CallAction.WARN)
            .with("sim-handle:hB", lookup, CallAction.WARN)
        val revokedB = actions.with("sim-handle:hB", lookup, CallAction.OFF)
        assertTrue(revokedB.mayLookUp("sim-handle:hA", lookup))
        assertFalse(revokedB.mayLookUp("sim-handle:hB", lookup))
        // Same physical slot, legacy slot cell Warn: still nobody through it.
        val legacy = revokedB.with("sim-slot:0", lookup, CallAction.WARN)
        assertFalse(legacy.mayLookUp("sim-handle:hB", lookup))
        assertTrue(legacy.mayLookUp("sim-handle:hA", lookup))
    }
}
