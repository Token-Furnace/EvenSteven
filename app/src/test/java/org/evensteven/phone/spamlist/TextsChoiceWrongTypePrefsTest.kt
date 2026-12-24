package org.evensteven.phone.spamlist

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.TextsChoice

/**
 * ES-SMS23 repair: wrong-type stored Texts prefs must never crash the
 * SettingsRepository Texts accessors; every malformed read fails closed per
 * its semantics (unset stays unset, malformed stops the chain at OFF) and
 * display/delivery share one resolver, so a seeded wrong type cannot make
 * them disagree.
 */
class TextsChoiceWrongTypePrefsTest {

    private class FakePrefs(seed: Map<String, Any?>) : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>(seed)

        override fun getAll(): Map<String, *> = map.toMap()
        override fun getString(key: String, defValue: String?): String? {
            val v = map[key]
            if (v == null) return defValue
            @Suppress("UNCHECKED_CAST")
            if (v !is String) throw ClassCastException("wrong type for $key")
            return v
        }
        override fun getBoolean(key: String, defValue: Boolean): Boolean {
            val v = map[key] ?: return defValue
            if (v !is Boolean) throw ClassCastException("wrong type for $key")
            return v
        }
        override fun getInt(key: String, defValue: Int): Int {
            val v = map[key] ?: return defValue
            if (v !is Int) throw ClassCastException("wrong type for $key")
            return v
        }
        override fun getLong(key: String, defValue: Long): Long {
            val v = map[key] ?: return defValue
            if (v !is Long) throw ClassCastException("wrong type for $key")
            return v
        }
        override fun getFloat(key: String, defValue: Float): Float {
            val v = map[key] ?: return defValue
            if (v !is Float) throw ClassCastException("wrong type for $key")
            return v
        }
        override fun getStringSet(key: String, defValue: MutableSet<String>?): MutableSet<String>? {
            val v = map[key] ?: return defValue
            @Suppress("UNCHECKED_CAST")
            if (v !is Set<*>) throw ClassCastException("wrong type for $key")
            return v as MutableSet<String>
        }
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor(map)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

    private class FakeEditor(private val map: LinkedHashMap<String, Any?>) : SharedPreferences.Editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            if (value == null) map.remove(key) else map[key] = value
            return this
        }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { map[key] = value }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { map[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { map[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { map[key] = value }
        override fun putStringSet(key: String, value: MutableSet<String>?): SharedPreferences.Editor = apply { map[key] = value }
        override fun remove(key: String): SharedPreferences.Editor = apply { map.remove(key) }
        override fun clear(): SharedPreferences.Editor = apply { map.clear() }
        override fun apply() {}
        override fun commit(): Boolean = true
    }

    internal fun repo(seed: Map<String, Any?>): SettingsRepository {
        val prefs = FakePrefs(seed)
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
        return SettingsRepository(context)
    }

    @Test
    fun wrongTypeCellsNeverCrashAndFailClosedToOff() {
        val repo = repo(mapOf(
            "sms_texts_choice_list-bad" to 1,
            "sms_texts_all_default" to true,
        ))
        assertEquals(TextsChoice.OFF, repo.textsChoice("list-bad"))
        assertEquals(TextsChoice.OFF, repo.allLineDefault())
        assertEquals(TextsChoice.OFF, repo.inheritedTextsChoice("list-bad"))
        assertEquals(TextsChoice.OFF, repo.effectiveTextsChoiceFor(1, "list-bad"))
        assertEquals(TextsChoice.OFF, repo.effectiveTextsChoiceFor(null, "list-bad"))
    }

    @Test
    fun wrongTypeSimOverrideNeverCrashExplicitOffNotInherited() {
        val repo = repo(mapOf(
            "sms_texts_sim_1_list-bad" to 7,
            "sms_texts_choice_list-bad" to "WARN",
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
        ))
        // present-but-malformed override: explicit OFF fail-closed, never unset->inherited
        assertEquals(TextsChoice.OFF, repo.simOverride(1, "list-bad"))
        assertEquals(TextsChoice.OFF, repo.effectiveTextsChoiceFor(1, "list-bad"))
        // inherited-only resolution still sees the valid cells
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoiceFor(null, "list-bad"))
        assertEquals(TextsChoice.WARN, repo.inheritedTextsChoice("list-bad"))
    }

    @Test
    fun unknownValueSimOverrideExplicitOffDisplayMatchesDelivery() {
        val repo = repo(mapOf(
            "sms_texts_sim_1_list-x" to "maybe",
            "sms_texts_choice_list-x" to "WARN",
        ))
        assertEquals(TextsChoice.OFF, repo.simOverride(1, "list-x"))
        assertEquals(TextsChoice.OFF, repo.effectiveTextsChoiceFor(1, "list-x"))
    }

    @Test
    fun absentOverrideStaysUnsetAndInherited() {
        val repo = repo(mapOf("sms_texts_all_default" to "WARN"))
        assertNull(repo.simOverride(1, "list-x"))
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoiceFor(1, "list-x"))
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoiceFor(null, "list-x"))
    }

    @Test
    fun unresolvableSubscriptionNeverFilters() {
        val repo = repo(mapOf("sms_texts_all_default" to "MOVE_TO_BLOCKED"))
        assertNull(repo.effectiveTextsChoiceFor(-1, "list-x"))
        assertNull(repo.effectiveTextsChoiceFor(Int.MAX_VALUE, "list-x"))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, repo.effectiveTextsChoiceFor(null, "list-x"))
    }

    @Test
    fun allLineDefaultWriteRoundTripsThroughResolver() {
        val repo = repo(emptyMap())
        repo.setAllLineDefault(TextsChoice.WARN)
        assertEquals(TextsChoice.WARN, repo.allLineDefault())
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoiceFor(1, "any-list"))
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoiceFor(null, "any-list"))
    }
}
