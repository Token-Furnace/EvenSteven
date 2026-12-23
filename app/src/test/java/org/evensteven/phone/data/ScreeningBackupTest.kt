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

    private val lines = sims + "sip:a" + "sip:b" + all
    private val lookupsEverywhere = lines.fold(plain) { choices, line -> choices.with(line, lookup, CallAction.WARN) }

    /** Every backup form: with and without passphrase, and one from a version that still saved lookups. */
    private fun files() = listOf(true, false).flatMap { withPassphrase ->
        listOf(screeningForBackup(stored(lookupsEverywhere), withPassphrase), stored(lookupsEverywhere)).map { it to !withPassphrase }
    }

    @Test fun `a backup holds no lookups`() {
        for (withPassphrase in listOf(true, false)) {
            assertFalse(screeningForBackup(stored(lookupsEverywhere), withPassphrase).toString().contains("lookup:"))
        }
    }

    @Test fun `after a restore no lookup is on until the user turns it on, and what was off here stays off`() {
        val here = listOf(ScreeningActions(), lookupsEverywhere) +
            lines.map { ScreeningActions().with(all, lookup, CallAction.WARN).with(it, lookup, CallAction.OFF) }
        for ((file, keep) in files()) for (current in here) {
            val once = restore(file, current, keep)
            for (restored in listOf(once, restore(file, once, keep))) {
                // "sip:back" is a line whose account id only the backup knows.
                for (line in lines + "sip:back") assertFalse("$line $keep", restored.mayLookUp(line, lookup))
                assertEquals(CallAction.SILENT, restored.actionFor("sip:a", CallRule.HIDDEN))
                val onAgain = restored.with(all, lookup, CallAction.WARN)
                for (line in lines - all) {
                    val offHere = current.choices[line]?.get(lookup) == CallAction.OFF
                    assertEquals("$line $keep", !offHere, onAgain.mayLookUp(line, lookup))
                }
            }
        }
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
