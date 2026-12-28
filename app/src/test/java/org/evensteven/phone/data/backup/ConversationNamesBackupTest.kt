package org.evensteven.phone.data.backup

import android.content.SharedPreferences
import org.evensteven.phone.data.ConversationNameRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationNamesBackupTest {
    private val group = "carrier:1|2125550101;2125550102"

    @Test
    fun `names round-trip through the backup part without raw thread keys`() {
        val source = ConversationNameRepository(FakePrefs())
        assertTrue(source.setGroupName(group, "Crew", isGroup = true))
        assertTrue(source.setGroupName("mms:1:abc", "  Club ", isGroup = true))

        val exported = source.exportBackup()
        assertFalse(exported.toString().contains("2125550101"))
        assertFalse(exported.toString().contains("carrier"))

        val target = ConversationNameRepository(FakePrefs())
        assertTrue(target.restoreBackup(JSONObject(exported.toString())))
        assertEquals(source.names().value, target.names().value)
        assertEquals("Crew", target.nameFor(group))
        assertEquals("Club", target.nameFor("mms:1:abc"))
    }

    @Test
    fun `an empty export is an empty object and restoring it clears existing names`() {
        assertEquals(0, ConversationNameRepository(FakePrefs()).exportBackup().length())

        val repo = ConversationNameRepository(FakePrefs())
        repo.setGroupName(group, "Crew", isGroup = true)
        assertTrue(repo.restoreBackup(JSONObject()))

        assertNull(repo.nameFor(group))
        assertTrue(repo.names().value.isEmpty())
    }

    @Test
    fun `an absent part is skipped so existing names stay`() {
        val repo = ConversationNameRepository(FakePrefs())
        repo.setGroupName(group, "Crew", isGroup = true)

        assertNull(conversationNamesPart(JSONObject().put("prefs", JSONObject()), repo::canRestoreBackup))
        assertEquals("Crew", repo.nameFor(group))

        val present = JSONObject().put("conversationNames", repo.exportBackup())
        assertEquals(
            repo.exportBackup().toString(),
            conversationNamesPart(present, repo::canRestoreBackup)?.toString(),
        )
    }

    @Test
    fun `a plain file never carries group names`() {
        val payload = JSONObject().put("conversationNames", JSONObject().put("k", "Crew"))
        assertTrue(runCatching { SettingsBackupCodec.plain(payload) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun `a damaged part is refused`() {
        val repo = ConversationNameRepository(FakePrefs())
        val damaged = listOf<Any>(
            "names", 3, JSONArray("[1]"), JSONObject().put("k", 1),
            JSONObject().put("k", ""), JSONObject().put("k", "   "),
            JSONObject().put("k", JSONObject.NULL), JSONObject().put("", "Name"),
        )
        for (bad in damaged) {
            val payload = JSONObject().put("conversationNames", bad)
            val thrown = runCatching { conversationNamesPart(payload, repo::canRestoreBackup) }.exceptionOrNull()
            assertEquals("$bad", BackupFailure.DAMAGED, (thrown as? BackupException)?.failure)
        }
        assertFalse(repo.restoreBackup(JSONObject().put("k", "   ")))
    }

    private class FakePrefs : SharedPreferences {
        private var values: Map<String, Any?> = emptyMap()

        override fun getAll(): Map<String, *> = values
        override fun edit(): SharedPreferences.Editor = Edit()
        override fun contains(key: String) = key in values
        override fun getString(key: String, d: String?) = values[key] as String? ?: d
        override fun getStringSet(key: String, d: Set<String>?): Set<String>? = d
        override fun getInt(key: String, d: Int) = values[key] as Int? ?: d
        override fun getLong(key: String, d: Long) = values[key] as Long? ?: d
        override fun getFloat(key: String, d: Float) = values[key] as Float? ?: d
        override fun getBoolean(key: String, d: Boolean) = values[key] as Boolean? ?: d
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
                values = ((if (cleared) emptyMap() else values) + puts).filterValues { it != null }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
