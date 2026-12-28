package org.evensteven.phone.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The test recorder saves both sides of a call as plain audio: never in a release build (#984). */
class TranscriptTapReleaseTest {

    @Test
    fun release_ignoresAnOnSavedByALabBuild_andLeavesTheSavedValue() {
        val app = FakeApp().apply { values["transcript_tap_enabled"] = true }
        val repository = SettingsRepository(app, transcriptTapAllowed = false)

        assertFalse(repository.isTranscriptTapEnabled())
        assertFalse(repository.settings.value.transcriptTapEnabled)
        assertEquals(true, app.values["transcript_tap_enabled"])
    }

    @Test
    fun release_cannotBeSwitchedOn_norByARestoredBackup() {
        val app = FakeApp()
        val repository = SettingsRepository(app, transcriptTapAllowed = false)

        repository.setTranscriptTapEnabled(true)
        assertFalse(repository.isTranscriptTapEnabled())
        assertFalse("transcript_tap_enabled" in app.values)

        val backup = JSONObject()
            .put("settings", JSONObject().put("transcript_tap_enabled", JSONObject().put("t", "b").put("v", true)))
            .put("smsScreening", JSONObject())
        assertTrue(repository.restorePrefs(backup, keepSimHandles = true))
        assertFalse(repository.isTranscriptTapEnabled())
    }

    @Test
    fun labBuild_keepsTheSwitch() {
        val app = FakeApp().apply { values["transcript_tap_enabled"] = true }
        val repository = SettingsRepository(app, transcriptTapAllowed = true)

        assertTrue(repository.isTranscriptTapEnabled())
        repository.setTranscriptTapEnabled(false)
        assertFalse(repository.isTranscriptTapEnabled())
        assertEquals(false, app.values["transcript_tap_enabled"])
    }

    @Test
    fun offUnlessTheCallerAllowsIt_andTheAppAllowsItInLabBuildsOnly() {
        val app = FakeApp().apply { values["transcript_tap_enabled"] = true }
        assertFalse(SettingsRepository(app).isTranscriptTapEnabled())

        val path = "src/main/java/org/evensteven/phone/EvenStevenApp.kt"
        val source = listOf(File(path), File("app/$path")).first { it.isFile }.readText()
        assertEquals(
            listOf("SettingsRepository(this, transcriptTapAllowed = BuildConfig.DEBUG)"),
            Regex("""(?<!Ring)SettingsRepository\(.*""").findAll(source).map { it.value }.toList(),
        )
    }

    /** One value store behind every preferences file. */
    private class FakeApp : ContextWrapper(null) {
        val values = HashMap<String, Any?>()

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            fake(SharedPreferences::class.java) { method, args ->
                when (method) {
                    "getAll" -> HashMap(values)
                    "edit" -> editor()
                    "contains" -> values.containsKey(args[0])
                    "registerOnSharedPreferenceChangeListener", "unregisterOnSharedPreferenceChangeListener" -> null
                    else -> values[args[0] as String] ?: args[1]
                }
            }

        private fun editor(): SharedPreferences.Editor {
            lateinit var self: SharedPreferences.Editor
            self = fake(SharedPreferences.Editor::class.java) { method, args ->
                when (method) {
                    "commit" -> true
                    "apply" -> null
                    "clear" -> self.also { values.clear() }
                    "remove" -> self.also { values.remove(args[0]) }
                    else -> self.also { values[args[0] as String] = args[1] }
                }
            }
            return self
        }

        private fun <T> fake(type: Class<T>, answer: (String, Array<Any?>) -> Any?): T = type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                answer(method.name, args ?: emptyArray())
            }
        )!!
    }
}
