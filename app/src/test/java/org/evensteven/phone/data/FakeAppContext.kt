package org.evensteven.phone.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences

internal open class FakeAppContext : ContextWrapper(null) {
    private val byName = HashMap<String, FakePrefs>()

    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        byName.getOrPut(name ?: "evensteven_settings") { FakePrefs() }
}

internal class FakePrefs(private val values: MutableMap<String, Any?> = mutableMapOf()) : SharedPreferences {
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
