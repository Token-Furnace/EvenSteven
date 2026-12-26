package org.evensteven.phone.data.backup

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Issue #783: a store that fails halfway through a restore puts every store back. Invented data only. */
class RestoreTransactionTest {
    private val lines = FakePrefs(mapOf("accounts" to "old-cipher", "n" to 1))
    private val settings = FakePrefs(mapOf("theme" to "DARK", "on" to true, "tags" to setOf("a"), "l" to 2L, "f" to 1.5f))
    private val ring = FakePrefs(mapOf("ring:1" to "bell"))
    private val stores = listOf(lines, settings, ring)
    private val before = stores.map { it.all }

    private fun step(prefs: FakePrefs, value: String) = RestoreTransaction.Step(
        checkpoint = { PrefsCheckpoint(prefs)::rollback },
        apply = { prefs.edit().clear().putString("restored", value).commit() },
    )

    private fun assertFailsUnchanged(steps: List<RestoreTransaction.Step>) {
        val e = assertThrows(BackupException::class.java) { RestoreTransaction.run(steps) }
        assertEquals(BackupFailure.WRITE_FAILED, e.failure)
        assertEquals(before, stores.map { it.all })
    }

    @Test
    fun successAppliesEveryStore() {
        RestoreTransaction.run(stores.map { step(it, "x") })
        stores.forEach { assertEquals(mapOf("restored" to "x"), it.all) }
    }

    @Test
    fun failedCommitInAnyStorePutsAllBack() {
        for (failing in stores) {
            failing.failCommits = 1
            assertFailsUnchanged(stores.map { step(it, "x") })
        }
    }

    @Test
    fun memoryIsPutBackEvenWhenTheStorageStaysFull() {
        ring.failCommits = 2
        assertFailsUnchanged(stores.map { step(it, "x") })
    }

    @Test
    fun throwingStepPutsAllBack() {
        val throwing = RestoreTransaction.Step(PrefsCheckpoint(ring).let { { it::rollback } }) { error("keystore") }
        assertFailsUnchanged(listOf(step(lines, "x"), step(settings, "x"), throwing))
    }

    @Test
    fun oneFailingUndoDoesNotStopTheOthers() {
        val broken = RestoreTransaction.Step({ { error("undo") } }) { false }
        assertFailsUnchanged(listOf(step(lines, "x"), step(settings, "x"), broken))
    }

    /** Like Android: a failed commit still changes the values in memory. */
    private class FakePrefs(initial: Map<String, Any?>) : SharedPreferences {
        private var values = initial
        var failCommits = 0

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
                return if (failCommits > 0) { failCommits--; false } else true
            }
            override fun apply() { commit() }
        }
    }
}
