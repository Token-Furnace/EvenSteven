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

    private fun restore(file: Map<String, Any?>, current: ScreeningActions, keepSimHandles: Boolean, wasEnabled: Boolean = true) =
        ScreeningConfigCodec.decode(screeningAfterRestore(file.mapValues { it.value!! }, current, keepSimHandles, wasEnabled)).actions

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

    @Test fun `a restore never turns on a lookup on a phone where nobody did`() {
        for ((file, keep) in files()) {
            val once = restore(file, ScreeningActions(), keep)
            for (restored in listOf(once, restore(file, once, keep))) {
                for (line in lines) assertFalse("$line $keep", restored.mayLookUp(line, lookup))
                assertEquals(CallAction.SILENT, restored.actionFor("sip:a", CallRule.HIDDEN))
            }
        }
    }

    @Test fun `a restore leaves every line's own lookup choice as it is, also when repeated`() {
        for ((file, keep) in files()) for (off in lines.filterNot { it.startsWith("sip:") }) {
            val here = ScreeningActions().with(all, lookup, CallAction.WARN).with(off, lookup, CallAction.OFF)
            val once = restore(file, here, keep)
            for (restored in listOf(once, restore(file, once, keep))) for (line in lines) {
                assertEquals("$off $line $keep", here.mayLookUp(line, lookup), restored.mayLookUp(line, lookup))
            }
        }
    }

    @Test fun `a SIP line with its lookup off does not get it back under another account id`() {
        val here = ScreeningActions().with(all, lookup, CallAction.WARN).with("sip:new-id", lookup, CallAction.OFF)
            .with("sip:b", lookup, CallAction.WARN)
        for ((file, keep) in files()) {
            val once = restore(file, here, keep)
            for (restored in listOf(once, restore(file, once, keep))) {
                assertFalse(restored.mayLookUp("sip:new-id", lookup))
                assertFalse(restored.mayLookUp("sip:old-id", lookup))
                assertEquals(true, restored.mayLookUp("sip:b", lookup))
            }
        }
    }

    @Test fun `a file that turns screening on starts no lookup`() {
        val here = ScreeningActions().with(all, lookup, CallAction.WARN).with("sip:a", lookup, CallAction.OFF)
        for ((file, keep) in files()) {
            val restored = restore(file, here, keep, wasEnabled = false)
            for (line in lines) assertFalse(line, restored.mayLookUp(line, lookup))
        }
    }

    @Test fun `a file with lookups off does not change those of this phone`() {
        val file = stored(ScreeningActions().with(all, lookup, CallAction.OFF).with("sip:a", lookup, CallAction.OFF))
        val here = ScreeningActions().with("sip:a", lookup, CallAction.WARN)
        for (keep in listOf(true, false)) assertEquals(here, restore(file, here, keep))
    }

    @Test fun `restoring it keeps the choices for this phone's SIM handle`() {
        val backup = stored(plain).mapValues { it.value!! }
        assertEquals(withHandle, ScreeningConfigCodec.decode(screeningAfterRestore(backup, withHandle, keepSimHandles = true, wasEnabled = true)).actions)
    }

    @Test fun `an older backup is migrated also when SIM handle choices stay`() {
        val old = mapOf("screening_enabled" to true, "screening_reject_withheld" to true)
        val restored = ScreeningConfigCodec.decode(screeningAfterRestore(old, withHandle.filterLines { it == handle }, keepSimHandles = true, wasEnabled = true)).actions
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
