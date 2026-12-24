package org.evensteven.phone.spamlist

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.TextsChoice

class SmsRestoreSweepPerListTest {

    private class FakePrefs(seed: Map<String, Any?>) : SharedPreferences {
        val map = LinkedHashMap<String, Any?>(seed)
        override fun getAll(): Map<String, *> = map.toMap()
        override fun getString(key: String, defValue: String?): String? {
            val v = map[key]
            if (v == null) return defValue
            @Suppress("UNCHECKED_CAST")
            if (v !is String) throw ClassCastException("wrong type for $key")
            return v as String
        }
        override fun getBoolean(key: String, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun getInt(key: String, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getStringSet(key: String, defValue: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor(map)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

    private class FakeEditor(val map: LinkedHashMap<String, Any?>) : SharedPreferences.Editor {
        override fun putString(k: String, v: String?): SharedPreferences.Editor = alsoPut { if (v != null) map[k] = v }
        override fun putBoolean(k: String, v: Boolean): SharedPreferences.Editor = alsoPut { map[k] = v }
        override fun putInt(k: String, v: Int): SharedPreferences.Editor = alsoPut { map[k] = v }
        override fun putLong(k: String, v: Long): SharedPreferences.Editor = alsoPut { map[k] = v }
        override fun putFloat(k: String, v: Float): SharedPreferences.Editor = alsoPut { map[k] = v }
        override fun putStringSet(k: String, v: MutableSet<String>?): SharedPreferences.Editor = alsoPut { v?.let { map[k] = it } }
        override fun remove(k: String): SharedPreferences.Editor = alsoPut { map.remove(k) }
        override fun clear(): SharedPreferences.Editor = alsoPut { map.clear() }
        override fun commit(): Boolean = true
        override fun apply() {}
        private fun alsoPut(f: () -> Unit): SharedPreferences.Editor { f(); return this }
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

    private val L = "11111111-1111-1111-1111-111111111111"
    private val M = "22222222-2222-2222-2222-222222222222"
    private val U = "33333333-3333-3333-3333-333333333333"

    @Test
    fun remappedAndSecondListWitnessesReplaceAll() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
            "sms_texts_sim_7_$L" to "OFF",
            "sms_texts_sim_7_$M" to "OFF",
        ))
        val fileTexts = mapOf<String, Any?>(
            "sms_texts_choice_old-l" to "WARN",
            "sms_texts_sim_7_old-l" to "WARN",
            "sms_texts_choice_old-m" to "WARN",
        )
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-l" to L, "old-m" to M),
            subsHere = setOf(9),
            listsHere = mapOf("https://l" to L, "https://m" to M),
            fileSpamPart = JSONArray(listOf(
                JSONObject().apply { put("id", "old-l"); put("url", "https://l") },
                JSONObject().apply { put("id", "old-m"); put("url", "https://m") },
            )),
            subRemap = mapOf(7 to 9),
            fileTexts = fileTexts,
            replaceAll = true,
        )
        assertTrue(ok)
        // B7 OFF on L survives the additive remap (old integer key untouched)
        assertTrue(prefs.map.containsKey("sms_texts_sim_7_$L"))
        assertEquals(TextsChoice.OFF, r.simOverride(7, L))
        // B7 OFF on second list M survives the per-list sweep
        assertTrue(prefs.map.containsKey("sms_texts_sim_7_$M"))
        assertEquals(TextsChoice.OFF, r.simOverride(7, M))
        // A maps to sub9 WARN
        assertEquals(TextsChoice.WARN, r.simOverride(9, L))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(9, L))
        assertFalse(prefs.map.containsKey("sms_texts_sim_7_old-l"))
    }

    @Test
    fun sameLiveUuidAbsentSubLocalOffPreserved() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_sim_7_$L" to "OFF",
        ))
        val fileTexts = mapOf<String, Any?>(
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
            "sms_texts_sim_7_$L" to "WARN",
        )
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf(L to L),
            subsHere = setOf(9),
            listsHere = mapOf("https://l" to L),
            fileSpamPart = JSONArray(listOf(JSONObject().apply { put("id", L); put("url", "https://l") })),
            subRemap = emptyMap(),
            fileTexts = fileTexts,
            replaceAll = true,
        )
        assertTrue(ok)
        assertTrue(prefs.map.containsKey("sms_texts_sim_7_$L"))
        assertEquals(TextsChoice.OFF, r.simOverride(7, L))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(7, L))
    }

    @Test
    fun untrustedPresentFailClosed() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
            "sms_texts_sim_8_old-u" to "WARN",
        ))
        val fileTexts = mapOf<String, Any?>(
            "sms_texts_choice_old-u" to "WARN",
            "sms_texts_sim_8_old-u" to "WARN",
        )
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = emptyMap(),
            subsHere = setOf(9),
            listsHere = emptyMap(),
            fileSpamPart = JSONArray(listOf(JSONObject().apply { put("id", "old-u"); put("url", "https://u") })),
            subRemap = emptyMap(),
            fileTexts = fileTexts,
            replaceAll = true,
        )
        assertTrue(ok)
        assertFalse(prefs.map.containsKey("sms_texts_sim_8_old-u"))
        assertFalse(prefs.map.containsKey("sms_texts_choice_old-u"))
    }
}
