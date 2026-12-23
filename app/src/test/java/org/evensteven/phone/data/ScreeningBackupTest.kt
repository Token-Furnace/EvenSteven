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
        val exported = withoutSimHandles(stored(withHandle))
        assertFalse(exported.toString().contains(handle))
        assertEquals(plain, ScreeningConfigCodec.decode(exported).actions)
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
