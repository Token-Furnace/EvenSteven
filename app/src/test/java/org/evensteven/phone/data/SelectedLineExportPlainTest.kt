package org.evensteven.phone.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.model.CallLineId

/**
 * ES-PEI23 c1 privacy repair pins: a plain settings export never carries a SIM
 * handle in selected_line_key - valid SIP choice retained, SIM handle and
 * malformed/truncated sim2:/sim: raw handles stripped - while the
 * passphrase-protected export ([includeSimHandles]) round-trips all of them.
 * Made-up identities only.
 */
class SelectedLineExportPlainTest {

    private class FakePrefs(seed: Map<String, Any?>) : SharedPreferences {
        val map = LinkedHashMap<String, Any?>(seed)
        override fun getAll(): Map<String, *> = map.toMap()
        override fun getString(key: String, defValue: String?): String? {
            val v = map[key]
            if (v == null) return defValue
            if (v !is String) throw ClassCastException("wrong type")
            return v
        }
        override fun getBoolean(key: String, defValue: Boolean): Boolean = defValue
        override fun getInt(key: String, defValue: Int): Int = defValue
        override fun getLong(key: String, defValue: Long): Long = defValue
        override fun getFloat(key: String, defValue: Float): Float = defValue
        override fun getStringSet(key: String, defValue: MutableSet<String>?): MutableSet<String>? = defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor(map)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

    private class FakeEditor(private val map: LinkedHashMap<String, Any?>) : SharedPreferences.Editor {
        private val puts = LinkedHashMap<String, Any?>()
        private val removes = mutableSetOf<String>()
        override fun putString(key: String, value: String?) = apply { puts[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
        override fun putInt(key: String, value: Int) = apply { puts[key] = value }
        override fun putLong(key: String, value: Long) = apply { puts[key] = value }
        override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
        override fun putStringSet(key: String, value: MutableSet<String>?) = apply { puts[key] = value }
        override fun remove(key: String) = apply { removes.add(key) }
        override fun clear() = apply { }
        override fun commit(): Boolean { puts.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }; removes.forEach { map.remove(it) }; return true }
        override fun apply() { commit() }
    }

    private fun repo(seed: Map<String, Any?>): Pair<SettingsRepository, FakePrefs> {
        val prefs = FakePrefs(seed)
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "evensteven_settings") prefs else FakePrefs(emptyMap())
        }
        return SettingsRepository(context) to prefs
    }

    private val KEY = "selected_line_key"

    private fun selected(backup: JSONObject): String? =
        backup.optJSONObject("settings")?.optJSONObject(KEY)?.optString("v")

    @Test
    fun plainExportStripsValidSimHandle() {
        val sim = CallLineId.Sim(packageName = "pkg", componentClassName = "cls", handleId = "h1", userId = 0)
        val (repo, prefs) = repo(mapOf(KEY to sim.storageKey, "other" to "x"))
        val plain = repo.exportPrefs(false)
        assertNull(selected(plain))
        assertEquals("x", plain.optJSONObject("settings")?.optJSONObject("other")?.optString("v"))
    }

    @Test
    fun plainExportStripsLegacyAndMalformedSimHandles() {
        for (raw in listOf("sim:cls|h1", "sim2:garbage", "sim2:4:pkg", "sim:", "sim2:")) {
            val (repo, prefs) = repo(mapOf(KEY to raw))
            val plain = repo.exportPrefs(false)
            assertNull("raw=$raw", selected(plain))
        }
    }

    @Test
    fun plainExportKeepsValidSipChoice() {
        val (repo, prefs) = repo(mapOf(KEY to "sip:acct-9"))
        val plain = repo.exportPrefs(false)
        assertEquals("sip:acct-9", selected(plain))
    }

    @Test
    fun protectedExportRoundTripsSimHandle() {
        val sim = CallLineId.Sim(packageName = "pkg", componentClassName = "cls", handleId = "h1", userId = 0)
        val (repo, prefs) = repo(mapOf(KEY to sim.storageKey))
        val prot = repo.exportPrefs(true)
        assertEquals(sim.storageKey, selected(prot))
    }

    @Test
    fun protectedRestoreRoundTripsSimHandleFreshStore() {
        val sim = CallLineId.Sim(packageName = "pkg", componentClassName = "cls", handleId = "h1", userId = 0)
        val (repo, prefs) = repo(mapOf(KEY to sim.storageKey))
        val prot = repo.exportPrefs(true)
        val (fresh, freshPrefs) = repo(emptyMap())
        assertTrue(fresh.restorePrefs(prot, keepSimHandles = false))
        assertEquals(sim.storageKey, freshPrefs.map[KEY])
    }

    // ES958 repair claim 16(c), corrected mechanism: a PROTECTED restore
    // does apply the file's selected line verbatim (keepSimHandles=false
    // path). It cannot land on a wrong SIM because resolution elsewhere
    // is by full Telecom quadruple equality (DialpadDecisionRegressionTest
    // pins foreign/ambiguous selections resolving to stale/unresolved);
    // a same-device protected restore round-trips its own selection.
    @Test
    fun protectedRestoreStoresForeignSelectionVerbatim() {
        val local = CallLineId.Sim(packageName = "pkg", componentClassName = "cls", handleId = "h-local", userId = 0)
        val foreign = CallLineId.Sim(packageName = "pkg", componentClassName = "cls", handleId = "h-foreign", userId = 0)
        val (source, _) = repo(mapOf(KEY to foreign.storageKey))
        val prot = source.exportPrefs(true)
        val (fresh, freshPrefs) = repo(mapOf(KEY to local.storageKey))
        assertTrue(fresh.restorePrefs(prot, keepSimHandles = false))
        assertEquals(foreign.storageKey, freshPrefs.map[KEY])
    }

    @Test
    fun plainRestoreKeepsLocalSelectedLine() {
        val sim = CallLineId.Sim(packageName = "pkg", componentClassName = "cls", handleId = "h1", userId = 0)
        val (repo, prefs) = repo(mapOf(KEY to sim.storageKey))
        val plain = repo.exportPrefs(false)
        assertNull(selected(plain))
        assertTrue(repo.restorePrefs(plain, keepSimHandles = true))
        assertEquals(sim.storageKey, prefs.map[KEY])
    }

    @Test
    fun legacyPlainEmbeddedForeignSimHandleStrippedLocalKept() {
        val sip = "sip:acct-local"
        val foreign = CallLineId.Sim(packageName = "f", componentClassName = "c", handleId = "h", userId = 0).storageKey
        val (repo, prefs) = repo(mapOf(KEY to sip))
        val legacy = JSONObject()
            .put("settings", JSONObject().put(KEY, JSONObject().put("t", "s").put("v", foreign)))
        assertTrue(repo.restorePrefs(legacy, keepSimHandles = true))
        assertEquals(sip, prefs.map[KEY])
    }
}
