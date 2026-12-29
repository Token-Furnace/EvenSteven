package org.evensteven.phone.data

import org.evensteven.phone.model.CallLineId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1588: a passphrase-less backup never carries a SIM line identifier in a line key. */
class PlainBackupLineKeysTest {

    private val sim = CallLineId.Sim(packageName = "pkg", componentClassName = "cls", handleId = "h-1", userId = 0)
    private val simKey = sim.storageKey
    private val legacy = "sim:cls|h-1"
    private val sip = "sip:acct-9"
    private val foreign = CallLineId.Sim(packageName = "f", componentClassName = "c", handleId = "h-f", userId = 0)

    private fun repo(): SettingsRepository {
        val app = FakeAppContext()
        return SettingsRepository(app, captionsSupported = { true }, captionsEngineInBuild = false)
    }

    private fun selected(backup: JSONObject): String? =
        backup.optJSONObject("settings")?.optJSONObject("selected_line_key")?.optString("v")

    private fun stored(repository: SettingsRepository): String? =
        repository.current.selectedLineId?.storageKey

    @Test
    fun scrub_dropsEverySimFormOfEveryLineKey_andKeepsTheRest() {
        val prefs = mapOf(
            "selected_line_key" to simKey,
            "emergency_no_sim_line_key" to legacy,
            "emergency_line_fail_line_key" to "sim2:garbage",
            "other" to "x",
        )
        val plain = lineKeysForBackup(prefs, includeSimHandles = false)
        assertFalse(plain.containsKey("selected_line_key"))
        assertFalse(plain.containsKey("emergency_no_sim_line_key"))
        assertFalse(plain.containsKey("emergency_line_fail_line_key"))
        assertEquals("x", plain["other"])
    }

    @Test
    fun scrub_keepsSimFormsBehindAPassphrase() {
        val prefs = mapOf("selected_line_key" to simKey, "emergency_no_sim_line_key" to legacy)
        val protected = lineKeysForBackup(prefs, includeSimHandles = true)
        assertEquals(simKey, protected["selected_line_key"])
        assertEquals(legacy, protected["emergency_no_sim_line_key"])
    }

    @Test
    fun scrub_keepsSipAndUnknownValues() {
        val prefs = mapOf("selected_line_key" to sip, "emergency_line_fail_line_key" to "anything")
        val plain = lineKeysForBackup(prefs, includeSimHandles = false)
        assertEquals(sip, plain["selected_line_key"])
        assertEquals("anything", plain["emergency_line_fail_line_key"])
    }

    @Test
    fun scrub_dropsMalformedSimPrefixes() {
        for (raw in listOf("sim:", "sim2:", "sim:cls|h1", "sim2:garbage", "sim2:4:pkg", "sim-slot:0", "sim-handle:x")) {
            val plain = lineKeysForBackup(mapOf("selected_line_key" to raw), includeSimHandles = false)
            assertFalse("raw=$raw", plain.containsKey("selected_line_key"))
        }
    }

    @Test
    fun plainImport_dropsSimNamedLineKeys_andKeepsSip() {
        val file = mapOf<String, Any>(
            "selected_line_key" to foreign.storageKey,
            "emergency_no_sim_line_key" to legacy,
            "emergency_line_fail_line_key" to sip,
        )
        val imported = plainImportLineKeys(file)
        assertFalse(imported.containsKey("selected_line_key"))
        assertFalse(imported.containsKey("emergency_no_sim_line_key"))
        assertEquals(sip, imported["emergency_line_fail_line_key"])
    }

    @Test
    fun plainExportOfSimSelectedLine_carriesNoIdentifier() {
        val repository = repo()
        repository.setSelectedLine(sim, markAsUserChosen = true)
        val plain = repository.exportPrefs(includeSimHandles = false)
        assertNull("plain backup must not carry the SIM line", selected(plain))
        assertFalse(plain.toString().contains("h-1"))
        val protected = repository.exportPrefs(includeSimHandles = true)
        assertEquals(simKey, selected(protected))
    }

    @Test
    fun plainExportKeepsValidSipChoice() {
        val repository = repo()
        repository.setSelectedLine(CallLineId.Sip("acct-9"), markAsUserChosen = true)
        val plain = repository.exportPrefs(includeSimHandles = false)
        assertEquals("sip:acct-9", selected(plain))
    }

    @Test
    fun restoringOwnPlainBackup_keepsThisPhonesSimSelectedLine() {
        val repository = repo()
        repository.setSelectedLine(sim, markAsUserChosen = true)
        val plain = repository.exportPrefs(includeSimHandles = false)
        assertNull(selected(plain))
        assertTrue(repository.restorePrefs(plain, keepSimHandles = true))
        assertEquals(simKey, stored(repository))
    }

    @Test
    fun legacyPlainFileWithForeignSimHandle_localKept() {
        val repository = repo()
        repository.setSelectedLine(CallLineId.Sip("acct-local"), markAsUserChosen = true)
        val legacy = JSONObject()
            .put("settings", JSONObject().put("selected_line_key", JSONObject().put("t", "s").put("v", foreign.storageKey)))
            .put("smsScreening", JSONObject())
        assertTrue(repository.restorePrefs(legacy, keepSimHandles = true))
        assertEquals("sip:acct-local", stored(repository))
    }

    @Test
    fun protectedRestore_appliesFileSelectionVerbatim() {
        val source = repo()
        source.setSelectedLine(foreign, markAsUserChosen = true)
        val prot = source.exportPrefs(includeSimHandles = true)
        val fresh = repo()
        assertTrue(fresh.restorePrefs(prot, keepSimHandles = false))
        assertEquals(foreign.storageKey, stored(fresh))
    }
}
