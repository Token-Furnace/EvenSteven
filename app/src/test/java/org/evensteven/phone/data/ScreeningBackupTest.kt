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

    @Test fun `a SIM with its lookup off never looks up after a restore`() {
        val lookup = CallRule.lookup("scamcallcheck")
        for (sim in listOf(handle, "sim:3", "sim-slot:0")) for (withPassphrase in listOf(true, false)) {
            val actions = plain.with(all, lookup, CallAction.WARN).with(sim, lookup, CallAction.OFF).with("sip:a", lookup, CallAction.WARN)
            val restored = ScreeningConfigCodec.decode(screeningForBackup(stored(actions), withPassphrase)).actions
            // Another phone may know the same SIM under any of these names.
            for (line in listOf(handle, "sim:3", "sim:1", "sim-slot:0", "sim-handle:new")) {
                assertFalse("$sim $withPassphrase $line", restored.mayLookUp(line, lookup))
            }
            assertEquals(true, restored.mayLookUp("sip:a", lookup))
            assertEquals(CallAction.SILENT, restored.actionFor("sip:a", CallRule.HIDDEN))
        }
        val everywhere = ScreeningActions().with(all, lookup, CallAction.WARN).with("sip:a", lookup, CallAction.OFF)
        assertEquals(everywhere, ScreeningConfigCodec.decode(screeningForBackup(stored(everywhere), false)).actions)
    }

    @Test fun `restoring it keeps the choices for this phone's SIM handle`() {
        val backup = stored(plain).mapValues { it.value!! }
        assertEquals(withHandle, ScreeningConfigCodec.decode(withSimHandleChoices(backup, withHandle)).actions)
    }

    @Test fun `an older backup is migrated also when SIM handle choices stay`() {
        val old = mapOf("screening_enabled" to true, "screening_reject_withheld" to true)
        val restored = ScreeningConfigCodec.decode(withSimHandleChoices(old, withHandle.filterLines { it == handle })).actions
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
