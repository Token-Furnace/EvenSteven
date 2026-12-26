package org.evensteven.phone.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.evensteven.phone.model.ContactListStyle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1382 INT-1a: contact-list display style persists, applies at once and rides the settings backup. */
class ContactListStyleSettingsTest {

    private fun app() = FakeAppContext()

    private fun repo(app: FakeAppContext) = SettingsRepository(
        app,
        captionsSupported = { true },
        captionsEngineInBuild = false,
    )

    private fun settings(app: FakeAppContext): FakePrefs =
        app.getSharedPreferences("evensteven_settings", 0) as FakePrefs

    @Test
    fun freshPhone_defaultsToGroupedByPerson() {
        val repository = repo(app())
        assertEquals(ContactListStyle.GROUPED_BY_PERSON, repository.current.contactListStyle)
        assertEquals(ContactListStyle.GROUPED_BY_PERSON, repository.settings.value.contactListStyle)
    }

    @Test
    fun setter_persistsAcrossRestart_andAppliesAtOnce_forBothStyles() {
        val context = app()
        val repository = repo(context)

        repository.setContactListStyle(ContactListStyle.ONE_PER_NUMBER)
        // Applied at once through the settings flow, no restart needed.
        assertEquals(ContactListStyle.ONE_PER_NUMBER, repository.settings.value.contactListStyle)
        assertEquals(ContactListStyle.ONE_PER_NUMBER, repository.current.contactListStyle)
        assertEquals("one_per_number", settings(context).getAll()["contact_list_style"])

        // A reopened repository (restart) reads the persisted choice back.
        assertEquals(ContactListStyle.ONE_PER_NUMBER, repo(context).current.contactListStyle)

        repository.setContactListStyle(ContactListStyle.GROUPED_BY_PERSON)
        assertEquals(ContactListStyle.GROUPED_BY_PERSON, repository.settings.value.contactListStyle)
        assertEquals("grouped_by_person", settings(context).getAll()["contact_list_style"])
        assertEquals(ContactListStyle.GROUPED_BY_PERSON, repo(context).current.contactListStyle)
    }

    @Test
    fun backup_carriesTheChoice_andRestoreRoundTripsBothStyles() {
        val context = app()
        val repository = repo(context)

        repository.setContactListStyle(ContactListStyle.ONE_PER_NUMBER)
        val exported = repository.exportPrefs(includeSimHandles = true)
        val settingsPart = exported.getJSONObject("settings")
        assertTrue("backup must carry contact_list_style", settingsPart.has("contact_list_style"))
        val entry = settingsPart.getJSONObject("contact_list_style")
        assertEquals("s", entry.getString("t"))
        assertEquals("one_per_number", entry.getString("v"))

        assertTrue(repository.restorePrefs(exported, keepSimHandles = true))
        assertEquals(ContactListStyle.ONE_PER_NUMBER, repository.current.contactListStyle)

        repository.setContactListStyle(ContactListStyle.GROUPED_BY_PERSON)
        val round = repository.exportPrefs(includeSimHandles = true)
        assertEquals("grouped_by_person", round.getJSONObject("settings").getJSONObject("contact_list_style").getString("v"))
        assertTrue(repository.restorePrefs(round, keepSimHandles = true))
        assertEquals(ContactListStyle.GROUPED_BY_PERSON, repository.current.contactListStyle)
        assertEquals(ContactListStyle.GROUPED_BY_PERSON, repo(context).current.contactListStyle)
    }

    @Test
    fun backupWithoutTheKey_restoresToGroupedByPerson() {
        val context = app()
        val repository = repo(context)
        repository.setContactListStyle(ContactListStyle.ONE_PER_NUMBER)

        val withoutKey = JSONObject()
            .put("settings", JSONObject())
            .put("smsScreening", JSONObject())
        assertTrue(repository.restorePrefs(withoutKey, keepSimHandles = true))
        assertEquals(ContactListStyle.GROUPED_BY_PERSON, repository.current.contactListStyle)
        assertFalse(settings(context).getAll().containsKey("contact_list_style"))
    }

    private class FakeAppContext : ContextWrapper(null) {
        private val byName = HashMap<String, FakePrefs>()

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            byName.getOrPut(name ?: "evensteven_settings") { FakePrefs() }
    }

    private class FakePrefs(private val values: MutableMap<String, Any?> = mutableMapOf()) : SharedPreferences {
        override fun getAll(): Map<String, *> = values
        override fun edit(): SharedPreferences.Editor = Edit()
        override fun contains(key: String) = key in values
        override fun getString(key: String, d: String?) = values[key] as? String ?: d
        override fun getStringSet(key: String, d: Set<String>?) = d
        override fun getInt(key: String, d: Int) = values[key] as? Int ?: d
        override fun getLong(key: String, d: Long) = values[key] as? Long ?: d
        override fun getFloat(key: String, d: Float) = values[key] as? Float ?: d
        override fun getBoolean(key: String, d: Boolean) = values[key] as? Boolean ?: d
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Edit : SharedPreferences.Editor {
            private var cleared = false
            private val puts = LinkedHashMap<String, Any?>()
            private fun put(k: String, v: Any?) = apply { puts[k] = v }
            override fun putString(k: String, v: String?) = put(k, v)
            override fun putStringSet(k: String, v: Set<String>?) = put(k, v)
            override fun putInt(k: String, v: Int) = put(k, v)
            override fun putLong(k: String, v: Long) = put(k, v)
            override fun putFloat(k: String, v: Float) = put(k, v)
            override fun putBoolean(k: String, v: Boolean) = put(k, v)
            override fun remove(k: String) = put(k, null)
            override fun clear() = apply { cleared = true }
            override fun commit(): Boolean {
                if (cleared) values.clear()
                puts.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
