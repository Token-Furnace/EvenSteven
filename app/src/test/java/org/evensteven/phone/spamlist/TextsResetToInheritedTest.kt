package org.evensteven.phone.spamlist

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.TextsChoice
import org.evensteven.phone.data.backup.SettingsBackupCodec

/**
 * ES-SMS23 reopened acceptance: per-list reset-to-inherited. Clearing the list's explicit Texts
 * choice (the per-list cell) and its per-line SIM choices returns the inherited all-lines default,
 * resolved live through the ONE shared resolver (SettingsRepository.effectiveTextsChoiceFor) so
 * display and delivery can never disagree; explicit OFF/WARN/MOVE are respected whenever they are
 * set. Persistence: prefs absence-of-explicit-key semantics after the reset survive restart/rebuild
 * and an export/import round-trip without silent re-materialization or stale explicit values.
 * Every scenario walks the actual manager paths (SettingsRepository instance methods), never the
 * pure companion snapshots.
 */
class TextsResetToInheritedTest {

    private class FakePrefs(seed: Map<String, Any?>) : SharedPreferences {
        val map = LinkedHashMap<String, Any?>(seed)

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
        private val puts = LinkedHashMap<String, Any?>()
        private val removes = mutableSetOf<String>()
        private var cleared = false
        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { puts[key] = value }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { puts[key] = value }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { puts[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { puts[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { puts[key] = value }
        override fun putStringSet(key: String, value: MutableSet<String>?): SharedPreferences.Editor = apply { puts[key] = value }
        override fun remove(key: String): SharedPreferences.Editor = apply { removes += key }
        override fun clear(): SharedPreferences.Editor = apply { cleared = true }
        override fun apply() { commit() }
        override fun commit(): Boolean {
            if (cleared) map.clear()
            removes.forEach { map.remove(it) }
            puts.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            return true
        }
    }

    private fun repo(seed: Map<String, Any?>): Pair<SettingsRepository, FakePrefs> {
        val prefs = FakePrefs(seed)
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "evensteven_settings") prefs else FakePrefs(emptyMap())
        }
        return SettingsRepository(context) to prefs
    }

    /** A rebuilt SettingsRepository over the SAME prefs instance: restart/rebuild of the manager. */
    private fun rebuild(prefs: FakePrefs): SettingsRepository {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "evensteven_settings") prefs else FakePrefs(emptyMap())
        }
        return SettingsRepository(context)
    }

    private val L = "list-a"
    private val simCell = "sms_texts_choice_$L"
    private fun simKey(sub: Int) = "sms_texts_sim_${sub}_$L"

    // ---------------------------------------------------------- behavior

    @Test
    fun cellResetReturnsInheritedAllLinesDefaultLiveThroughSharedResolver() {
        val (r, prefs) = repo(mapOf("sms_texts_all_default" to "WARN"))
        r.setTextsChoice(L, TextsChoice.MOVE_TO_BLOCKED)
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(null, L))
        assertTrue(prefs.map.containsKey(simCell))

        r.resetListToInherited(L)
        assertFalse("cell cleared", prefs.map.containsKey(simCell))
        assertNull(r.simOverride(1, L))
        // inherited all-lines default on both channels of the shared resolver
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(null, L))
        assertEquals(TextsChoice.WARN, r.inheritedTextsChoice(L))
        // live: the inherited default follows a later all-lines write without re-setting the cell
        r.setAllLineDefault(TextsChoice.MOVE_TO_BLOCKED)
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(null, L))
        assertFalse("no silent re-materialization of the cell", prefs.map.containsKey(simCell))
    }

    @Test
    fun simRevertReturnsInheritedCellThenAllLinesDefault() {
        val (r, prefs) = repo(emptyMap())
        r.setTextsChoice(L, TextsChoice.WARN)
        r.setSimOverride(1, L, TextsChoice.MOVE_TO_BLOCKED)
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(2, L))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(null, L))

        // the wired per-line revert clears exactly this line's override
        r.removeSimOverride(1, L)
        assertNull(r.simOverride(1, L))
        assertFalse(prefs.map.containsKey(simKey(1)))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(null, L))

        // then the list reset drops the cell too: the line inherits the all-lines default (OFF here)
        r.resetListToInherited(L)
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(null, L))
        assertEquals(TextsChoice.OFF, r.inheritedTextsChoice(L))
    }

    @Test
    fun removeSimTextsParityAndInvalidSubGuard() {
        val (r, prefs) = repo(mapOf("sms_texts_all_default" to "WARN"))
        r.setTextsChoice(L, TextsChoice.MOVE_TO_BLOCKED)
        r.setSimOverride(1, L, TextsChoice.WARN)
        r.setSimOverride(2, L, TextsChoice.OFF)
        r.removeSimTexts(2, L)
        assertFalse(prefs.map.containsKey(simKey(2)))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(2, L))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(1, L))
        r.removeSimTexts(-1, L)
        assertTrue("invalid sub never clears a stored override", prefs.map.containsKey(simKey(1)))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(1, L))
    }

    @Test
    fun removeTextsChoiceCellResetParityKeepsPerLineExplicit() {
        val (r, prefs) = repo(mapOf("sms_texts_all_default" to "WARN"))
        r.setTextsChoice(L, TextsChoice.MOVE_TO_BLOCKED)
        r.setSimOverride(1, L, TextsChoice.OFF)
        r.removeTextsChoice(L)
        assertFalse(prefs.map.containsKey(simCell))
        assertEquals("OFF", prefs.map[simKey(1)])
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(null, L))
    }

    @Test
    fun resetListToInheritedIsListLevelOnlyClearsCellPerLineExplicitSurvives() {
        val (r, prefs) = repo(mapOf("sms_texts_all_default" to "WARN"))
        r.setTextsChoice(L, TextsChoice.MOVE_TO_BLOCKED)
        r.setSimOverride(1, L, TextsChoice.WARN)
        r.setSimOverride(2, L, TextsChoice.MOVE_TO_BLOCKED)
        r.setSimOverride(5, L, TextsChoice.OFF)
        val tickBefore = r.textsSignal.value
        r.resetListToInherited(L)
        assertTrue("reset bumps the Texts recompose tick", r.textsSignal.value > tickBefore)
        assertFalse("cell cleared", prefs.map.containsKey(simCell))
        // scope separation: the list-level reset never touches per-line explicit choices
        assertEquals("WARN", prefs.map[simKey(1)])
        assertEquals("MOVE_TO_BLOCKED", prefs.map[simKey(2)])
        assertEquals("OFF", prefs.map[simKey(5)])
        for (sub in listOf(1, 2, 5)) assertNotNull("override $sub lost", r.simOverride(sub, L))
        // per-line effective unchanged: the surviving explicit override still wins per line
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(2, L))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(5, L))
        // the inherited chain (chip) now reads the all-lines default
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(null, L))
        assertEquals(TextsChoice.WARN, r.inheritedTextsChoice(L))
    }

    @Test
    fun explicitChoicesRespectedWhenSetAndOnlyThisListReset() {
        val (r, prefs) = repo(mapOf("sms_texts_all_default" to "MOVE_TO_BLOCKED"))
        r.setTextsChoice(L, TextsChoice.OFF)
        // explicit OFF respected when set: never the inherited MOVE
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(null, L))

        val other = "list-b"
        r.setTextsChoice(other, TextsChoice.WARN)
        r.setSimOverride(1, other, TextsChoice.MOVE_TO_BLOCKED)
        r.resetListToInherited(L)
        // the other list keeps its explicit cell and per-line override untouched
        assertEquals(TextsChoice.WARN, r.textsChoice(other))
        assertEquals("WARN", prefs.map["sms_texts_choice_$other"])
        assertEquals("MOVE_TO_BLOCKED", prefs.map["sms_texts_sim_1_$other"])
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(1, other))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(null, other))
    }

    @Test
    fun resetNeverTouchesOtherListsSuffixCollisionsOrNonTextsKeys() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_all_default" to "OFF",
            "sms_texts_sim_1_a_b" to "MOVE_TO_BLOCKED",
            "sms_texts_choice_a_b" to "WARN",
            "sms_texts_sim_1_list-b" to "WARN",
            "sms_texts_choice_list-b" to "MOVE_TO_BLOCKED",
            "keep_list-b" to "x",
        ))
        r.resetListToInherited("list-b")
        // a list whose id merely ends with this one is untouched
        assertEquals("MOVE_TO_BLOCKED", prefs.map["sms_texts_sim_1_a_b"])
        assertEquals("WARN", prefs.map["sms_texts_choice_a_b"])
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(1, "a_b"))
        // non-Texts keys are never part of a Texts reset
        assertEquals("x", prefs.map["keep_list-b"])
        // scope separation: the list-level reset clears exactly this list's cell, and this list's
        // own per-line override survives it untouched
        assertFalse(prefs.map.containsKey("sms_texts_choice_list-b"))
        assertEquals("WARN", prefs.map["sms_texts_sim_1_list-b"])
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(1, "list-b"))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(null, "list-b"))
    }

    @Test
    fun resetNeverWipesAllLinesDefaultEvenForListIdDefault() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_all_default" to "WARN",
            "sms_texts_choice_default" to "MOVE_TO_BLOCKED",
            "sms_texts_sim_1_default" to "OFF",
        ))
        r.resetListToInherited("default")
        assertEquals(TextsChoice.WARN, r.allLineDefault())
        assertEquals("WARN", prefs.map["sms_texts_all_default"])
        assertFalse(prefs.map.containsKey("sms_texts_choice_default"))
        // scope separation: the per-line explicit OFF survives the list-level reset and is respected
        assertEquals("OFF", prefs.map["sms_texts_sim_1_default"])
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, "default"))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(null, "default"))
    }

    @Test
    fun emptyListIdResetIsANoOp() {
        val (r, prefs) = repo(mapOf("sms_texts_all_default" to "WARN", simCell to "MOVE_TO_BLOCKED", simKey(1) to "WARN"))
        r.resetListToInherited("")
        assertEquals("MOVE_TO_BLOCKED", prefs.map[simCell])
        assertEquals("WARN", prefs.map[simKey(1)])
        // nothing changed: the stored SIM override still wins over the cell, exactly as before the no-op
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(null, L))
    }

    // ---------------------------------------------------------- persistence

    @Test
    fun restartRebuildKeepsInheritedAbsenceAndNeverReMaterializes() {
        val (r, prefs) = repo(mapOf("sms_texts_all_default" to "WARN"))
        r.setTextsChoice(L, TextsChoice.MOVE_TO_BLOCKED)
        r.setSimOverride(1, L, TextsChoice.WARN)
        r.setSimOverride(2, L, TextsChoice.MOVE_TO_BLOCKED)
        r.resetListToInherited(L)
        // line 1 keeps its explicit override; line 2 too; the cell is gone
        val again = rebuild(prefs)
        assertEquals(TextsChoice.WARN, again.effectiveTextsChoiceFor(1, L))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, again.effectiveTextsChoiceFor(2, L))
        assertEquals(TextsChoice.WARN, again.effectiveTextsChoiceFor(3, L))
        assertEquals(TextsChoice.WARN, again.effectiveTextsChoiceFor(null, L))
        // the reset cell stays absent across the rebuild: no silent re-materialization
        assertFalse(prefs.map.containsKey(simCell))
        // the surviving per-line overrides are explicit choices, not stale leftovers of the reset
        assertEquals("WARN", prefs.map[simKey(1)])
        assertEquals("MOVE_TO_BLOCKED", prefs.map[simKey(2)])
        // absence-of-explicit-key semantics: a later all-lines write resolves live, cell still absent
        again.setAllLineDefault(TextsChoice.MOVE_TO_BLOCKED)
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, again.effectiveTextsChoiceFor(3, L))
        assertEquals(TextsChoice.WARN, again.effectiveTextsChoiceFor(1, L))
        assertFalse("reads never re-materialize the cell", prefs.map.containsKey(simCell))
    }

    @Test
    fun storeRefreshRebuildNeverReMaterializesResetChoices() {
        val folder = java.nio.file.Files.createTempDirectory("reset-refresh").toFile()
        val number = "+12025550143"
        val offer = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/", countryCode = "1")
        var answer: () -> SpamListResponse = { SpamListResponse(200, "$number\n".toByteArray(), "\"v1\"", null) }
        val s = SpamListStore(folder, { answer() }, { 1_000L }).apply { load() }
        s.add(offer)
        val id = s.lists.value.single().id
        s.refresh(id)
        val (r, prefs) = repo(mapOf("sms_texts_all_default" to "WARN"))
        r.setTextsChoice(id, TextsChoice.MOVE_TO_BLOCKED)
        r.setSimOverride(1, id, TextsChoice.OFF)
        r.resetListToInherited(id)
        s.refresh(id)
        s.refreshAll()
        assertFalse("refresh never re-materializes the reset cell", prefs.map.containsKey("sms_texts_choice_$id"))
        // the explicit per-line OFF survives the refresh/rebuild untouched (scope separation)
        assertEquals("OFF", prefs.map["sms_texts_sim_1_$id"])
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, id))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(null, id))
        folder.deleteRecursively()
    }

    @Test
    fun exportImportRoundTripPreservesInheritedEffectiveWithoutReMaterialization() {
        val dir = java.nio.file.Files.createTempDirectory("reset-roundtrip").toFile()
        val store = SpamListStore(dir)
        val (a, _) = repo(mapOf("sms_texts_all_default" to "WARN"))
        // phone A reset the list: no cell, no per-line overrides - inherited WARN is the effective mode
        val settings = a.exportPrefs(includeSimHandles = true).getJSONObject("settings")
        val spamPart = JSONArray(listOf(entry("uuid-a", URL).put("termsAcceptedMs", 1)))
        val payload = JSONObject().put("settings", settings).put("spamLists", spamPart)
        val envelope = SettingsBackupCodec.decrypt(
            SettingsBackupCodec.encrypt(payload, "passphrase".toCharArray()), "passphrase".toCharArray())

        val (b, prefsB) = repo(mapOf("sms_texts_all_default" to "MOVE_TO_BLOCKED"))
        assertTrue(b.restorePrefs(envelope, keepSimHandles = false, listsInFile = true))
        assertTrue(store.restoreBackup(envelope.getJSONArray("spamLists"), withPrivate = true))
        val restoredIds = store.restoredIds
        val listsHere = store.lists.value.associate { it.offer.url to it.id }
        val fileTexts = mutableMapOf<String, Any?>()
        for (k in settings.keys()) {
            if (!k.startsWith("sms_texts_")) continue
            fileTexts[k] = settings.getJSONObject(k).opt("v")
        }
        assertTrue(b.alignTextsKeysAfterSpamRestore(
            restoredIds = restoredIds,
            subsHere = setOf(1),
            listsHere = listsHere,
            fileSpamPart = envelope.getJSONArray("spamLists"),
            subRemap = emptyMap(),
            fileTexts = fileTexts,
            replaceAll = true,
        ))
        val newId = listsHere[URL]!!
        // inherited effective preserved through the round-trip: no cell re-materialized for the reset list
        assertFalse(prefsB.map.containsKey("sms_texts_choice_$newId"))
        assertTrue(prefsB.map.keys.none { it.startsWith("sms_texts_sim_") && it.endsWith("_$newId") })
        assertEquals(TextsChoice.WARN, b.allLineDefault())
        assertEquals(TextsChoice.WARN, b.inheritedTextsChoice(newId))
        assertEquals(TextsChoice.WARN, b.effectiveTextsChoiceFor(1, newId))
        assertEquals(TextsChoice.WARN, b.effectiveTextsChoiceFor(null, newId))
        dir.deleteRecursively()
    }

    // ------------------------------------------- textsScan mode after reset under global MOVE/WARN

    @Test
    fun effectiveModeAfterResetUnderGlobalMoveWarnViaManagerPaths() {
        val (r, _) = repo(mapOf("sms_texts_all_default" to "MOVE_TO_BLOCKED"))
        r.setTextsChoice(L, TextsChoice.WARN)
        r.setSimOverride(1, L, TextsChoice.OFF)
        r.resetListToInherited(L)
        // override-free lines inherit the global MOVE mode textsScan would apply ...
        for (sub in listOf(2, 9)) assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(sub, L))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(null, L))
        // ... while the surviving explicit per-line OFF is respected when set, never inherited MOVE
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, L))
        // explicit choices respected when set again after the reset
        r.setTextsChoice(L, TextsChoice.OFF)
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(2, L))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(null, L))
        r.setSimOverride(2, L, TextsChoice.WARN)
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(2, L))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(3, L))
        r.resetListToInherited(L)
        // scope separation: line 2 keeps its explicit WARN override across the list-level reset
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(2, L))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(3, L))
        r.removeSimOverride(2, L)
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.effectiveTextsChoiceFor(2, L))

        val (w, _) = repo(mapOf("sms_texts_all_default" to "WARN"))
        w.setTextsChoice(L, TextsChoice.MOVE_TO_BLOCKED)
        w.setSimOverride(1, L, TextsChoice.MOVE_TO_BLOCKED)
        w.resetListToInherited(L)
        // explicit MOVE per line respected when set even under global WARN ...
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, w.effectiveTextsChoiceFor(1, L))
        // ... override-free lines inherit WARN
        for (sub in listOf(4, 7)) assertEquals(TextsChoice.WARN, w.effectiveTextsChoiceFor(sub, L))
        assertEquals(TextsChoice.WARN, w.effectiveTextsChoiceFor(null, L))
        // unresolvable subscriptions stay null (no filtering match at all) whatever the reset did
        assertNull(w.effectiveTextsChoiceFor(-1, L))
        assertNull(w.effectiveTextsChoiceFor(Int.MAX_VALUE, L))
    }

    // ---------------------------------------------------------- display / UI state

    @Test
    fun displayChipAndPerLineUiReadInheritedThroughSharedResolver() {
        val section = mainFile("java/org/evensteven/phone/ui/settings/SettingsSpamListsSection.kt")
        val resetAt = section.indexOf("spam_list_texts_reset")
        assertTrue(resetAt >= 0)
        val resetWindow = section.substring(resetAt - 400, resetAt + 300)
        assertTrue(resetWindow.contains("onResetTexts(list.id)"))
        assertTrue(resetWindow.contains("enabled = textsGate"))
        assertTrue(section.contains("resetListToInherited(it)"))
        // the row chips read the inherited chain through the shared resolver, delivery-identical
        assertTrue(section.contains("textsChoiceOf = { repo.effectiveTextsChoiceFor(null, it) ?: TextsChoice.OFF }"))
        assertTrue(section.contains("onSetAllLineDefault = { choice -> repo.setAllLineDefault(choice) }"))

        val dialog = mainFile("java/org/evensteven/phone/ui/settings/PerLineTextsDialog.kt")
        assertTrue(dialog.contains("repo.effectiveTextsChoiceFor(subId, listId)"))
        assertTrue(dialog.contains("repo.removeSimOverride(subId, listId)"))
        assertTrue(dialog.contains("spam_list_texts_revert"))
        assertTrue(dialog.contains("R.string.spam_list_texts_inherited"))
        val revertGuard = dialog.substringAfter("if (override != null)").substringBefore("Spacer")
        assertTrue(revertGuard.contains("removeSimOverride"))
    }

    private fun entry(id: String?, url: String) = JSONObject().apply {
        id?.let { put("id", it) }
        put("url", url)
    }

    private val URL = "https://list.example.org/spam"

    private fun mainFile(relative: String): String = listOf(
        File("src/main/$relative"),
        File("app/src/main/$relative"),
        File("../app/src/main/$relative"),
    ).first { it.exists() }.readText()
}
