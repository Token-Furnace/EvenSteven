package org.evensteven.phone.data

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.ui.settings.rejectingOnAllLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ScreeningBackupTest {
    private val all = ScreeningActions.ALL_LINES
    private val handle = "sim-handle:lab-handle"
    private val plain = ScreeningActions().with("sip:a", CallRule.HIDDEN, CallAction.SILENT)
    private val withHandle = plain.with(handle, CallRule.HIDDEN, CallAction.REJECT)

    private fun stored(actions: ScreeningActions) = ScreeningConfigCodec.encode(ScreeningConfig(enabled = true, actions = actions))

    @Test fun `a backup without passphrase leaves the SIM handle out and keeps every other line`() {
        val exported = screeningForBackup(stored(withHandle), includeSimHandles = false)
        assertFalse(exported.toString().contains(handle))
        assertEquals(plain, ScreeningConfigCodec.decode(exported).actions)
    }

    private val lookup = CallRule.lookup("scamcallcheck")
    private val sims = listOf(handle, "sim:1", "sim:3", "sim-slot:0", "sim-handle:new")

    private fun restore(file: Map<String, Any?>, current: ScreeningActions, keepSimHandles: Boolean) =
        ScreeningConfigCodec.decode(screeningAfterRestore(file.mapValues { it.value!! }, current, keepSimHandles)).actions

    @Test fun `a SIM with its lookup off never looks up after a restore, whatever it is called there`() {
        for (sim in listOf(handle, "sim:3", "sim-slot:0")) for (withPassphrase in listOf(true, false)) {
            val actions = plain.with(all, lookup, CallAction.WARN).with(sim, lookup, CallAction.OFF)
                .with("sim:1", lookup, CallAction.WARN).with("sip:a", lookup, CallAction.WARN)
            val restored = restore(screeningForBackup(stored(actions), withPassphrase), ScreeningActions(), !withPassphrase)
            for (line in sims) assertFalse("$sim $withPassphrase $line", restored.mayLookUp(line, lookup))
            assertEquals(true, restored.mayLookUp("sip:a", lookup))
            assertEquals(CallAction.SILENT, restored.actionFor("sip:a", CallRule.HIDDEN))
        }
    }

    @Test fun `a lookup on for one SIM number is not carried to another phone`() {
        val one = ScreeningActions().with("sim:1", lookup, CallAction.WARN).with("sim:1", CallRule.HIDDEN, CallAction.REJECT)
        val restored = restore(screeningForBackup(stored(one), true), ScreeningActions(), false)
        assertFalse(restored.mayLookUp("sim:1", lookup))
        assertEquals(CallAction.REJECT, restored.actionFor("sim:1", CallRule.HIDDEN))
    }

    @Test fun `a restore does not turn on a lookup that a SIM on this phone has off`() {
        val file = stored(ScreeningActions().with(all, lookup, CallAction.WARN).with(handle, lookup, CallAction.WARN))
        for (sim in sims) for (keep in listOf(true, false)) {
            val once = restore(file, ScreeningActions().with(sim, lookup, CallAction.OFF), keep)
            val twice = restore(file, once, keep)
            for (restored in listOf(once, twice, twice.with(all, lookup, CallAction.WARN))) {
                assertFalse("$sim $keep", restored.mayLookUp(sim, lookup))
            }
        }
    }

    @Test fun `a restore does not turn on a lookup that is off for all lines here`() {
        val lines = sims + "sip:a"
        val file = stored((lines + all).fold(ScreeningActions()) { choices, line -> choices.with(line, lookup, CallAction.WARN) })
        for (keep in listOf(true, false)) {
            val once = restore(file, ScreeningActions().with(all, lookup, CallAction.OFF), keep)
            for (restored in listOf(once, restore(file, once, keep))) for (line in lines) {
                assertFalse("$line $keep", restored.mayLookUp(line, lookup))
            }
        }
    }

    @Test fun `lookups survive a backup when no SIM has them off`() {
        val everywhere = ScreeningActions().with(all, lookup, CallAction.WARN).with("sip:a", lookup, CallAction.OFF)
            .with(handle, lookup, CallAction.WARN)
        assertEquals(everywhere, restore(screeningForBackup(stored(everywhere), true), ScreeningActions(), false))
    }

    @Test fun `restoring it keeps the choices for this phone's SIM handle`() {
        val backup = stored(plain).mapValues { it.value!! }
        assertEquals(withHandle, ScreeningConfigCodec.decode(screeningAfterRestore(backup, withHandle, keepSimHandles = true)).actions)
    }

    @Test fun `an older backup is migrated also when SIM handle choices stay`() {
        val old = mapOf("screening_enabled" to true, "screening_reject_withheld" to true)
        val restored = ScreeningConfigCodec.decode(screeningAfterRestore(old, withHandle.filterLines { it == handle }, keepSimHandles = true)).actions
        assertEquals(CallAction.REJECT, restored.actionFor(all, CallRule.HIDDEN))
        assertEquals(CallAction.OFF, restored.actionFor(all, CallRule.SCAM_CODE))
        assertEquals(CallAction.REJECT, restored.actionFor(handle, CallRule.HIDDEN))
    }

    @Test fun `a block switch changes its own rule and keeps a milder choice when it does not move`() {
        val config = ScreeningConfig(actions = ScreeningActions().with(all, CallRule.SCAM_CODE, CallAction.SILENT))
        assertEquals(config, config.rejectingOnAllLines(CallRule.SCAM_CODE, on = false))
        val on = config.rejectingOnAllLines(CallRule.HIDDEN, on = true)
        assertEquals(CallAction.REJECT, on.actions.actionFor("sim:1", CallRule.HIDDEN))
        assertEquals(CallAction.OFF, on.rejectingOnAllLines(CallRule.HIDDEN, on = false).actions.actionFor("sim:1", CallRule.HIDDEN))
        assertEquals(CallAction.SILENT, on.actions.actionFor("sim:1", CallRule.SCAM_CODE))
    }
}
