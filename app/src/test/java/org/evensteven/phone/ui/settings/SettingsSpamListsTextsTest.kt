package org.evensteven.phone.ui.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.evensteven.phone.R
import org.evensteven.phone.appseam.seamTextsChoice
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.TextsChoice
import org.junit.Assert.assertEquals
import org.junit.Test

/** Compose-free checks for the spam-list Texts Off / Warn / Move to Blocked controls. */
class SettingsSpamListsTextsTest {

    @Test
    fun `three texts choices are offered in order with distinct labels`() {
        assertEquals(
            listOf(TextsChoice.OFF, TextsChoice.WARN, TextsChoice.MOVE_TO_BLOCKED),
            textsChoices,
        )
        assertEquals(R.string.access_state_off, TextsChoice.OFF.label)
        assertEquals(R.string.spam_list_texts_warn, TextsChoice.WARN.label)
        assertEquals(R.string.spam_list_texts_move_blocked, TextsChoice.MOVE_TO_BLOCKED.label)
    }

    @Test
    fun `stored name mapper defaults to OFF and round-trips every choice`() {
        for (choice in textsChoices) {
            assertEquals(choice, textsChoiceFromName(choice.name))
            assertEquals(choice, seamTextsChoice(choice.name))
        }
        assertEquals(TextsChoice.OFF, textsChoiceFromName(null))
        assertEquals(TextsChoice.OFF, textsChoiceFromName(""))
        assertEquals(TextsChoice.OFF, textsChoiceFromName("FUTURE_VALUE"))
        assertEquals(TextsChoice.OFF, seamTextsChoice(null))
        assertEquals(TextsChoice.OFF, seamTextsChoice("FUTURE_VALUE"))
    }

    @Test
    fun `default is OFF and a per-list choice overrides the all-lists default`() {
        val app = FakeApp()
        val repo = SettingsRepository(app)

        assertEquals(TextsChoice.OFF, repo.allLineDefaultTextsChoice())
        assertEquals(TextsChoice.OFF, repo.effectiveTextsChoice("list-a"))
        assertEquals(TextsChoice.OFF, repo.effectiveTextsChoice("list-b"))

        repo.setAllLineDefaultTextsChoice(TextsChoice.WARN)
        assertEquals(TextsChoice.WARN, repo.allLineDefaultTextsChoice())
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoice("list-a"))
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoice("list-b"))

        repo.setTextsChoice("list-a", TextsChoice.MOVE_TO_BLOCKED)
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, repo.textsChoice("list-a"))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, repo.effectiveTextsChoice("list-a"))
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoice("list-b"))
        assertEquals("MOVE_TO_BLOCKED", app.values["sms_texts_choice_list-a"])
        assertEquals("WARN", app.values["sms_texts_all_default"])

        // Resetting the per-list choice falls back to the all-lists default.
        repo.removeTextsChoice("list-a")
        assertEquals(TextsChoice.WARN, repo.effectiveTextsChoice("list-a"))
    }

    /** One value store behind every preferences file, enough for SettingsRepository. */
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
