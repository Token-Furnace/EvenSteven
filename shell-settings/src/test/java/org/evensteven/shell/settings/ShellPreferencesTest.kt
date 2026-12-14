package org.evensteven.shell.settings

import android.content.SharedPreferences
import org.evensteven.phone.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for [ShellPreferences] against an in-memory fake of the platform
 * [SharedPreferences] store. The fake plays the role of the existing
 * `evensteven_settings` file: tests pre-seed it with legacy raw values
 * (`theme_mode` string keys exactly as the original SettingsRepository
 * wrote them) and assert reads/writes, defaults and invalid handling.
 *
 * The public `ShellPreferences(context)` constructor is compile-verified by
 * the library/app build; it is a thin delegation to the same store and
 * cannot run on the JVM stub android.jar, so logic is exercised through the
 * internal SharedPreferences constructor.
 */
class ShellPreferencesTest {

    private class FakeSharedPreferences(
        val map: MutableMap<String, Any?> = mutableMapOf()
    ) : SharedPreferences {

        /** Keys actually written via Editor, to prove reads never write. */
        val writtenKeys = mutableSetOf<String>()
        var editCount = 0

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? {
            if (!map.containsKey(key)) return defValue
            // Throws ClassCastException for a non-String stored value,
            // exactly like the real Android SharedPreferences.
            return map[key] as String?
        }
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValue: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValue
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor {
            editCount++
            return FakeEditor()
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clear = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor =
                apply { key?.let { pending[it] = value; writtenKeys += it } }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { key?.let { pending[it] = values; writtenKeys += it } }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
                apply { key?.let { pending[it] = value; writtenKeys += it } }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
                apply { key?.let { pending[it] = value; writtenKeys += it } }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
                apply { key?.let { pending[it] = value; writtenKeys += it } }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
                apply { key?.let { pending[it] = value; writtenKeys += it } }
            override fun remove(key: String?): SharedPreferences.Editor =
                apply { key?.let { removed += it; writtenKeys += it } }
            override fun clear(): SharedPreferences.Editor = apply { clear = true }

            override fun commit(): Boolean { persist(); return true }
            override fun apply() = persist()

            private fun persist() {
                if (clear) map.clear()
                map.keys.removeAll(removed)
                // putString(key, null) removes the key, as on Android.
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }

    @Test
    fun missingKeyDefaultsToSystemWithoutWriting() {
        val fake = FakeSharedPreferences()
        val prefs = ShellPreferences(fake)

        assertEquals(ThemeMode.SYSTEM, prefs.themeMode)
        assertEquals(0, fake.editCount)
        assertTrue(fake.map.isEmpty())
        assertFalse(fake.contains("theme_mode"))
    }

    @Test
    fun invalidStoredValueFallsBackToSystemWithoutWriting() {
        val fake = FakeSharedPreferences(mutableMapOf<String, Any?>("theme_mode" to "BOGUS"))
        val prefs = ShellPreferences(fake)

        assertEquals(ThemeMode.SYSTEM, prefs.themeMode)
        // Original behaviour: invalid reads do not rewrite the stored value.
        assertEquals("BOGUS", fake.map["theme_mode"])
        assertEquals(0, fake.editCount)
    }

    @Test
    fun emptyAndNullStoredValuesFallBackToSystem() {
        val emptyFake = FakeSharedPreferences(mutableMapOf<String, Any?>("theme_mode" to ""))
        assertEquals(ThemeMode.SYSTEM, ShellPreferences(emptyFake).themeMode)

        val nullFake = FakeSharedPreferences(mutableMapOf<String, Any?>("theme_mode" to null))
        assertEquals(ThemeMode.SYSTEM, ShellPreferences(nullFake).themeMode)
    }

    @Test
    fun legacyPreseededValueIsRead() {
        // Exactly what the pre-extraction SettingsRepository persisted.
        val fake = FakeSharedPreferences(mutableMapOf<String, Any?>("theme_mode" to "OLED_BLACK"))
        assertEquals(ThemeMode.OLED_BLACK, ShellPreferences(fake).themeMode)
    }

    @Test
    fun setPersistsEnumNameUnderLegacyKeyAndSurvivesRecreate() {
        val fake = FakeSharedPreferences()
        ShellPreferences(fake).themeMode = ThemeMode.DARK

        assertEquals("DARK", fake.map["theme_mode"])
        // Recreate: a fresh ShellPreferences over the same store sees it.
        assertEquals(ThemeMode.DARK, ShellPreferences(fake).themeMode)

        ShellPreferences(fake).themeMode = ThemeMode.LIGHT
        assertEquals("LIGHT", fake.map["theme_mode"])
        assertEquals(ThemeMode.LIGHT, ShellPreferences(FakeSharedPreferences(fake.map)).themeMode)
    }

    @Test
    fun everyEnumConstantRoundTrips() {
        for (mode in ThemeMode.values()) {
            val fake = FakeSharedPreferences()
            val prefs = ShellPreferences(fake)
            prefs.themeMode = mode
            assertEquals(mode.name, fake.map["theme_mode"])
            assertEquals(mode, prefs.themeMode)
        }
    }


    @Test
    fun enumDeclarationUnchanged() {
        assertEquals(
            listOf("SYSTEM", "LIGHT", "DARK", "OLED_BLACK"),
            ThemeMode.values().map { it.name }
        )
        assertEquals(listOf(0, 1, 2, 3), ThemeMode.values().map { it.ordinal })
    }

    @Test
    fun caseAndWhitespaceVariantsFallBackToSystemWithoutWriting() {
        // Original used case-sensitive Enum.valueOf inside runCatching -> SYSTEM.
        for (raw in listOf("dark", "Dark", "DARK ", " DARK", "system", "OLED", "SYSTEM1", "0", "-1", "null", " ")) {
            val fake = FakeSharedPreferences(mutableMapOf<String, Any?>("theme_mode" to raw))
            assertEquals("raw='$raw'", ThemeMode.SYSTEM, ShellPreferences(fake).themeMode)
            assertEquals("raw='$raw' must not be rewritten", raw, fake.map["theme_mode"])
            assertEquals(0, fake.editCount)
        }
    }

    @Test
    fun nonStringStoredValueFallsBackToSystemWithoutWriting() {
        // Real prefs.getString throws ClassCastException; the original
        // runCatching caught it -> SYSTEM.
        for (stored in listOf<Any>(2, true, 2.5f)) {
            val fake = FakeSharedPreferences(mutableMapOf<String, Any?>("theme_mode" to stored))
            assertEquals("stored=$stored", ThemeMode.SYSTEM, ShellPreferences(fake).themeMode)
            assertEquals(stored, fake.map["theme_mode"])
            assertEquals(0, fake.editCount)
        }
    }

    @Test
    fun sameInstanceReflectsExternalStoreChangeOnNextRead() {
        // Getter re-reads the store on every access (no cached field), so a
        // second ShellPreferences over the same file sees writes immediately.
        val fake = FakeSharedPreferences(mutableMapOf<String, Any?>("theme_mode" to "LIGHT"))
        val prefs = ShellPreferences(fake)
        assertEquals(ThemeMode.LIGHT, prefs.themeMode)
        fake.map["theme_mode"] = "DARK"
        assertEquals(ThemeMode.DARK, prefs.themeMode)
        fake.map.remove("theme_mode")
        assertEquals(ThemeMode.SYSTEM, prefs.themeMode)
    }

    @Test
    fun writesTouchNoUnrelatedKeys() {
        val fake = FakeSharedPreferences(
            mutableMapOf<String, Any?>(
                "theme_mode" to "LIGHT",
                "dynamic_color" to false,
                "push_enabled" to true,
                "selected_line_key" to "sip:abc"
            )
        )
        val prefs = ShellPreferences(fake)

        // Read path writes nothing at all.
        assertEquals(ThemeMode.LIGHT, prefs.themeMode)
        assertEquals(0, fake.editCount)

        prefs.themeMode = ThemeMode.OLED_BLACK

        assertEquals(setOf("theme_mode"), fake.writtenKeys)
        assertEquals(false, fake.map["dynamic_color"])
        assertEquals(true, fake.map["push_enabled"])
        assertEquals("sip:abc", fake.map["selected_line_key"])
        assertEquals(4, fake.map.size)
    }
}
