package org.evensteven.phone.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.service.LiveCaptionsSupport
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834 NPU gate: repository rules with and without a supported NPU. */
class LiveCaptionsGateTest {

    private fun ctx(): FakeAppContext = FakeAppContext()

    private fun settings(app: FakeAppContext): FakePrefs =
        app.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE) as FakePrefs

    private fun repo(app: FakeAppContext, supported: Boolean, engineInBuild: Boolean = true) = SettingsRepository(
        app,
        captionsEngineInBuild = engineInBuild,
        captionsSupportState = MutableStateFlow(
            if (supported) LiveCaptionsSupport.State.SUPPORTED else LiveCaptionsSupport.State.UNSUPPORTED,
        ),
        captionsScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    )

    private fun repoWithState(
        app: FakeAppContext,
        state: MutableStateFlow<LiveCaptionsSupport.State>,
    ) = SettingsRepository(
        app,
        captionsEngineInBuild = true,
        captionsSupportState = state,
        captionsScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    )

    @Test
    fun unsupported_storedTrue_staysOff_andPersistsFalseOnceOnLoad() {
        val app = ctx()
        settings(app).seed("captions_enabled", true)
        val repository = repo(app, supported = false)

        assertFalse(repository.settings.value.captionsEnabled)
        assertFalse(repository.isCaptionsEnabled())
        assertEquals(false, settings(app).getBoolean("captions_enabled", true))
    }

    @Test
    fun buildWithoutEngine_keepsTheStoredChoiceForTheNextBuild() {
        val app = ctx()
        settings(app).seed("captions_enabled", true)

        val without = repo(app, supported = false, engineInBuild = false)
        assertFalse(without.settings.value.captionsEnabled)
        assertFalse(without.isCaptionsEnabled())

        assertTrue(repo(app, supported = true).isCaptionsEnabled())
    }

    @Test
    fun unsupported_setTrue_changesNothing_falseStillWorks() {
        val app = ctx()
        val repository = repo(app, supported = false)
        val before = settings(app).all.toMap()
        if (!BuildConfig.DEBUG) assertFalse(settings(app).contains("captions_enabled"))

        repository.setCaptionsEnabled(true)
        assertFalse(repository.settings.value.captionsEnabled)
        assertFalse(repository.isCaptionsEnabled())
        assertEquals(before, settings(app).all)

        repository.setCaptionsEnabled(false)
        assertFalse(repository.settings.value.captionsEnabled)
        assertEquals(false, settings(app).getBoolean("captions_enabled", true))
    }

    @Test
    fun unsupported_setTrue_keepsAnAbsentKeyAbsent() {
        val app = ctx()
        val repository = repo(app, supported = false, engineInBuild = false)
        val before = settings(app).all.toMap()
        assertFalse(settings(app).contains("captions_enabled"))

        repository.setCaptionsEnabled(true)

        assertFalse(repository.isCaptionsEnabled())
        assertEquals(before, settings(app).all)
        assertFalse(settings(app).contains("captions_enabled"))
    }

    @Test
    fun unsupported_labDefaultTrue_isPersistedFalseOnceOnLoad() {
        val app = ctx()
        repo(app, supported = false)
        // The lab build defaults captions on; the gate persists false once.
        if (BuildConfig.DEBUG) assertEquals(false, settings(app).getBoolean("captions_enabled", true))
        assertFalse(settings(app).getBoolean("captions_enabled", false))
    }

    @Test
    fun unsupported_restoredTrue_staysOff_andIsPersistedFalse() {
        val app = ctx()
        val repository = repo(app, supported = false)
        val backup = JSONObject()
            .put("settings", JSONObject().put("captions_enabled", JSONObject().put("t", "b").put("v", true)))
            .put("smsScreening", JSONObject())
        assertTrue(repository.restorePrefs(backup, keepSimHandles = true))

        assertFalse(repository.settings.value.captionsEnabled)
        assertFalse(repository.isCaptionsEnabled())
        assertEquals(false, settings(app).getBoolean("captions_enabled", true))
    }

    @Test
    fun supported_storedTrue_isTodaysBehaviour() {
        val app = ctx()
        settings(app).seed("captions_enabled", true)
        val repository = repo(app, supported = true)

        assertTrue(repository.settings.value.captionsEnabled)
        assertTrue(repository.isCaptionsEnabled())
        assertTrue(settings(app).getBoolean("captions_enabled", false))

        repository.setCaptionsEnabled(false)
        assertFalse(repository.isCaptionsEnabled())
        repository.setCaptionsEnabled(true)
        assertTrue(repository.isCaptionsEnabled())
        assertTrue(settings(app).getBoolean("captions_enabled", false))
    }

    @Test
    fun supported_restoredTrue_staysOn() {
        val app = ctx()
        val repository = repo(app, supported = true)
        val backup = JSONObject()
            .put("settings", JSONObject().put("captions_enabled", JSONObject().put("t", "b").put("v", true)))
            .put("smsScreening", JSONObject())
        assertTrue(repository.restorePrefs(backup, keepSimHandles = true))

        assertTrue(repository.settings.value.captionsEnabled)
        assertTrue(repository.isCaptionsEnabled())
        assertTrue(settings(app).getBoolean("captions_enabled", false))
    }

    @Test
    fun unknown_storedTrue_neverPersistsFalse_andStaysOffUntilKnown() {
        val app = ctx()
        settings(app).seed("captions_enabled", true)
        val state = MutableStateFlow(LiveCaptionsSupport.State.UNKNOWN)
        val repository = repoWithState(app, state)

        // The stored choice survives untouched on disk and in memory,
        // but captions do not run while the hardware check is unknown.
        assertTrue(settings(app).getBoolean("captions_enabled", false))
        assertTrue(repository.settings.value.captionsEnabled)
        assertFalse(repository.isCaptionsEnabled())

        // Turning on is refused while unknown - and writes nothing.
        repository.setCaptionsEnabled(true)
        assertTrue(settings(app).getBoolean("captions_enabled", false))
        assertFalse(repository.isCaptionsEnabled())
    }

    @Test
    fun unknownToUnsupported_persistsFalseWhenTheVerdictLands() {
        val app = ctx()
        settings(app).seed("captions_enabled", true)
        val state = MutableStateFlow(LiveCaptionsSupport.State.UNKNOWN)
        val repository = repoWithState(app, state)
        assertTrue(settings(app).getBoolean("captions_enabled", false))

        state.value = LiveCaptionsSupport.State.UNSUPPORTED

        assertFalse(repository.settings.value.captionsEnabled)
        assertFalse(repository.isCaptionsEnabled())
        assertEquals(false, settings(app).getBoolean("captions_enabled", true))
    }

    @Test
    fun unknownToSupported_keepsTheStoredTrueAndEnables() {
        val app = ctx()
        settings(app).seed("captions_enabled", true)
        val state = MutableStateFlow(LiveCaptionsSupport.State.UNKNOWN)
        val repository = repoWithState(app, state)
        assertTrue(settings(app).getBoolean("captions_enabled", false))

        state.value = LiveCaptionsSupport.State.SUPPORTED

        assertTrue(repository.settings.value.captionsEnabled)
        assertTrue(repository.isCaptionsEnabled())
        assertTrue(settings(app).getBoolean("captions_enabled", false))
    }

    @Test
    fun unknown_setFalseStillWorksAndPersists() {
        val app = ctx()
        settings(app).seed("captions_enabled", true)
        val state = MutableStateFlow(LiveCaptionsSupport.State.UNKNOWN)
        val repository = repoWithState(app, state)

        repository.setCaptionsEnabled(false)

        assertFalse(repository.settings.value.captionsEnabled)
        assertEquals(false, settings(app).getBoolean("captions_enabled", true))
    }

    private companion object {
        const val SETTINGS = "evensteven_settings"
    }

    private class FakeAppContext : ContextWrapper(null) {
        private val byName = HashMap<String, FakePrefs>()

        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            byName.getOrPut(name ?: SETTINGS) { FakePrefs() }
    }

    private class FakePrefs(private val values: MutableMap<String, Any?> = mutableMapOf()) : SharedPreferences {
        fun seed(key: String, value: Any?) {
            values[key] = value
        }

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
