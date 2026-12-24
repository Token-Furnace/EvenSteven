package org.evensteven.phone.data

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationNameRepositoryTest {
    private val prefs = FakePrefs()
    private val repo = ConversationNameRepository(prefs)

    private val single = "carrier:1|2125550101"
    private val group = "carrier:1|2125550101;2125550102"
    private val singleHash = "2ab1713273cdf1c2ab98ad76efc9f8a185b0d260919938a8c4c890fce446451c"
    private val groupHash = "c4f62f19f1f4b075e278e52423f009803e4a62a810f0e7d02450816bee264f6b"

    @Test
    fun `set trims and stores under the hashed thread key`() {
        assertTrue(repo.setGroupName(single, "  Family  ", isGroup = true))

        assertEquals("Family", repo.nameFor(single))
        assertEquals(mapOf(singleHash to "Family"), repo.names().value)
        assertEquals(setOf(singleHash), prefs.all.keys)
    }

    @Test
    fun `clear removes the name`() {
        repo.setGroupName(group, "Crew", isGroup = true)

        assertTrue(repo.clearGroupName(group))

        assertNull(repo.nameFor(group))
        assertTrue(repo.names().value.isEmpty())
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `blank removes an entry and is never stored`() {
        repo.setGroupName(group, "Crew", isGroup = true)

        assertTrue(repo.setGroupName(group, "   ", isGroup = true))
        assertNull(repo.nameFor(group))
        assertTrue(prefs.all.isEmpty())

        assertTrue(repo.setGroupName(single, "", isGroup = true))
        assertTrue(repo.names().value.isEmpty())
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `a direct thread is never named and the call changes nothing`() {
        assertFalse(repo.setGroupName(single, "Alice", isGroup = false))
        assertNull(repo.nameFor(single))
        assertTrue(repo.names().value.isEmpty())
        assertTrue(prefs.all.isEmpty())

        repo.setGroupName(group, "Crew", isGroup = true)
        assertFalse(repo.setGroupName(group, "Other", isGroup = false))
        assertEquals("Crew", repo.nameFor(group))
    }

    @Test
    fun `the stored key is a hash and carries no raw thread digits`() {
        repo.setGroupName(single, "Family", isGroup = true)

        val key = repo.names().value.keys.single()
        assertEquals(singleHash, key)
        assertFalse(key.contains("2125550101"))
        assertFalse(key.contains("carrier"))
        assertFalse(prefs.all.keys.single().contains("2125550101"))
    }

    @Test
    fun `a changed group member set is a different key`() {
        val biggerGroup = "carrier:1|2125550101;2125550102;2125550103"
        repo.setGroupName(group, "Crew", isGroup = true)

        assertEquals("Crew", repo.nameFor(group))
        assertNull(repo.nameFor(biggerGroup))
        assertEquals(setOf(groupHash), repo.names().value.keys)

        repo.setGroupName(biggerGroup, "Big crew", isGroup = true)
        assertEquals(setOf(groupHash, "09e0ce5fbd23d5220d4a81209b1f145e37d0cecf380a1461aa2b84410e98b0d0"), repo.names().value.keys)
        assertEquals("Crew", repo.nameFor(group))
        assertEquals("Big crew", repo.nameFor(biggerGroup))
    }

    @Test
    fun `checkpoint puts the names back`() {
        repo.setGroupName(group, "Crew", isGroup = true)
        val undo = repo.checkpoint()

        repo.setGroupName(single, "Solo", isGroup = true)
        repo.setGroupName(group, "Changed", isGroup = true)
        undo()

        assertEquals(mapOf(groupHash to "Crew"), repo.names().value)
        assertEquals("Crew", repo.nameFor(group))
        assertNull(repo.nameFor(single))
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
