package org.evensteven.phone.spamlist

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.TextsChoice
import org.evensteven.phone.data.backup.PrefsCheckpoint
import org.evensteven.phone.data.backup.SettingsBackupCodec
import org.evensteven.phone.data.textsRemapBeforeCommit

/**
 * ES-SMS23 restore-split B: the Texts prefs a restore brought back name lists by the ids they
 * had on the phone that made the file; after the spam-list part succeeded they follow the lists
 * to the ids they have here (SettingsRepository.alignTextsKeysAfterSpamRestore), and a plain
 * backup escalates a per-SIM explicit OFF before the SIM keys leave the file (exportPrefs).
 * Every scenario walks the prefs the way restorePrefs leaves them, then the alignment step.
 */
class TextsRestoreSplitBTest {

    private class FakePrefs(seed: Map<String, Any?>) : SharedPreferences {
        val map = LinkedHashMap<String, Any?>(seed)
        var failCommits = 0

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
        override fun edit(): SharedPreferences.Editor = FakeEditor(map, this)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

    private class FakeEditor(private val map: LinkedHashMap<String, Any?>, private val prefs: FakePrefs) : SharedPreferences.Editor {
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
            return if (prefs.failCommits > 0) { prefs.failCommits--; false } else true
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

    private fun entry(id: String?, url: String) = JSONObject().apply {
        id?.let { put("id", it) }
        put("url", url)
    }

    private val URL = "https://list.example.org/spam"

    // ---------------------------------------------------------------- remap

    @Test
    fun freshPhoneRestoreNewUuidExplicitOffSurvives() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_choice_old-a" to "WARN",
            "sms_texts_sim_1_old-a" to "OFF",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to "new-b"),
            subsHere = setOf(1),
            listsHere = mapOf(URL to "new-b"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
        )
        assertTrue(ok)
        // the SIM override follows the list to its new id, value unchanged
        assertEquals(TextsChoice.OFF, r.simOverride(1, "new-b"))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, "new-b"))
        assertEquals(TextsChoice.WARN, r.inheritedTextsChoice("new-b"))
        assertFalse(prefs.map.containsKey("sms_texts_sim_1_old-a"))
        assertFalse(prefs.map.containsKey("sms_texts_choice_old-a"))
        assertTrue(prefs.map.containsKey("sms_texts_choice_new-b"))
    }

    @Test
    fun existingPhoneDifferentUuidFollowsTheListItAlreadyHas() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_choice_old-a" to "MOVE_TO_BLOCKED",
            "sms_texts_sim_2_old-a" to "WARN",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to "own-uuid"),
            subsHere = setOf(1, 2),
            listsHere = mapOf(URL to "own-uuid"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
        )
        assertTrue(ok)
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.textsChoice("own-uuid"))
        assertEquals(TextsChoice.WARN, r.simOverride(2, "own-uuid"))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(2, "own-uuid"))
        assertFalse(prefs.map.containsKey("sms_texts_sim_2_old-a"))
    }

    @Test
    fun simSubIdIsNeverRemappedToAnotherSubscription() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_sim_3_old-a" to "WARN",
            "sms_texts_sim_4_old-a" to "MOVE_TO_BLOCKED",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to "new-b"),
            subsHere = setOf(3, 4),
            listsHere = mapOf(URL to "new-b"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
        )
        assertTrue(ok)
        assertEquals(TextsChoice.WARN, r.simOverride(3, "new-b"))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.simOverride(4, "new-b"))
        assertEquals(setOf("sms_texts_sim_3_new-b", "sms_texts_sim_4_new-b"),
            prefs.map.keys.filter { it.startsWith("sms_texts_sim_") }.toSet())
    }

    // ------------------------------------------------- absent SIM on this phone

    @Test
    fun absentSimExplicitOffBecomesAllLinesOffNeverInheritedMove() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
            "sms_texts_choice_old-a" to "WARN",
            "sms_texts_sim_9_old-a" to "OFF",
            "sms_texts_sim_8_old-a" to "WARN",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to "new-b"),
            subsHere = setOf(1),
            listsHere = mapOf(URL to "new-b"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
        )
        assertTrue(ok)
        // the SIM this phone does not have is dropped entirely ...
        assertNull(r.simOverride(9, "new-b"))
        assertNull(r.simOverride(8, "new-b"))
        assertFalse(prefs.map.keys.any { it.startsWith("sms_texts_sim_9_") || it.startsWith("sms_texts_sim_8_") })
        // ... but its explicit OFF must not come back as inherited MOVE
        assertEquals(TextsChoice.OFF, r.textsChoice("new-b"))
        assertEquals(TextsChoice.OFF, r.inheritedTextsChoice("new-b"))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, "new-b"))
    }

    @Test
    fun absentSimWithoutOffNeverEscalates() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
            "sms_texts_sim_9_old-a" to "WARN",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to "new-b"),
            subsHere = setOf(1),
            listsHere = mapOf(URL to "new-b"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
        )
        assertTrue(ok)
        assertNull(r.simOverride(9, "new-b"))
        assertFalse(prefs.map.containsKey("sms_texts_choice_new-b"))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.inheritedTextsChoice("new-b"))
    }

    @Test
    fun changedSimUnderGlobalMoveExplicitOffSurvivesNoEscalation() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
            "sms_texts_sim_1_old-a" to "OFF",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to "new-b"),
            subsHere = emptySet(),
            listsHere = mapOf(URL to "new-b"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
        )
        assertTrue(ok)
        // the SIM changed: the integer alone is not trusted, so the override is dropped ...
        assertNull(r.simOverride(1, "new-b"))
        // ... and its explicit OFF must not come back as an inherited MOVE: all-lines OFF, kept
        assertEquals(TextsChoice.OFF, r.textsChoice("new-b"))
        assertEquals(TextsChoice.OFF, r.inheritedTextsChoice("new-b"))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, "new-b"))
        assertTrue(prefs.map.containsKey("sms_texts_choice_new-b"))
        assertEquals("OFF", prefs.map["sms_texts_choice_new-b"])
        // no escalation: the all-line default keeps its MOVE, never transferred to the list
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.allLineDefault())
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, TextsChoice.valueOf(prefs.map["sms_texts_all_default"] as String))
    }

    // ------------------------------------------------------- no id / no match

    @Test
    fun missingIdInFileRestoresTextsOff() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
            "sms_texts_choice_old-a" to "WARN",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = emptyMap(),
            subsHere = setOf(1),
            listsHere = mapOf(URL to "new-b"),
            fileSpamPart = JSONArray(listOf(entry(null, URL))),
        )
        assertTrue(ok)
        assertEquals(TextsChoice.OFF, r.textsChoice("new-b"))
        assertEquals(TextsChoice.OFF, r.inheritedTextsChoice("new-b"))
        assertFalse(prefs.map.containsKey("sms_texts_choice_old-a"))
    }

    @Test
    fun unmatchedIdInFileRestoresTextsOff() {
        val (r, prefs) = repo(mapOf("sms_texts_choice_old-a" to "WARN"))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("other-old" to "new-b"),
            subsHere = setOf(1),
            listsHere = mapOf(URL to "new-b"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
        )
        assertTrue(ok)
        assertEquals(TextsChoice.OFF, r.textsChoice("new-b"))
        assertFalse(prefs.map.containsKey("sms_texts_choice_old-a"))
    }

    @Test
    fun choiceForListNotRestoredHereIsDroppedNotLeaked() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_choice_gone" to "WARN",
            "sms_texts_choice_old-a" to "WARN",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to "new-b"),
            subsHere = setOf(1),
            listsHere = mapOf(URL to "new-b"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
        )
        assertTrue(ok)
        assertFalse(prefs.map.containsKey("sms_texts_choice_gone"))
        assertFalse(prefs.map.containsKey("sms_texts_choice_old-a"))
        assertEquals(TextsChoice.WARN, r.textsChoice("new-b"))
    }

    // ------------------------------------------------------------- export

    @Test
    fun plainExportEscalatesOffAtExportBeforeSimKeysLeftOut() {
        val (r, _) = repo(mapOf(
            "sms_texts_sim_1_list-a" to "OFF",
            "sms_texts_sim_2_list-a" to "WARN",
            "sms_texts_choice_list-a" to "WARN",
        ))
        val plain = r.exportPrefs(includeSimHandles = false).getJSONObject("settings")
        assertEquals("OFF", plain.getJSONObject("sms_texts_choice_list-a").getString("v"))
        assertFalse(plain.has("sms_texts_sim_1_list-a"))
        assertFalse(plain.has("sms_texts_sim_2_list-a"))
        // a SIM override that is not OFF never escalates
        val seeded = mapOf("sms_texts_sim_2_list-b" to "WARN")
        val (warnOnly, _) = repo(seeded)
        val plainB = warnOnly.exportPrefs(includeSimHandles = false).getJSONObject("settings")
        assertFalse(plainB.has("sms_texts_choice_list-b"))
        assertFalse(plainB.has("sms_texts_sim_2_list-b"))
    }

    @Test
    fun protectedExportKeepsSimKeysWithoutEscalation() {
        val (r, _) = repo(mapOf(
            "sms_texts_sim_1_list-a" to "OFF",
            "sms_texts_choice_list-a" to "WARN",
        ))
        val kept = r.exportPrefs(includeSimHandles = true).getJSONObject("settings")
        assertEquals("OFF", kept.getJSONObject("sms_texts_sim_1_list-a").getString("v"))
        assertEquals("WARN", kept.getJSONObject("sms_texts_choice_list-a").getString("v"))
    }

    @Test
    fun typedUrlStaysOutOfPlainBackupsUnchanged() {
        val dir = java.nio.file.Files.createTempDirectory("splitb-typed").toFile()
        val store = SpamListStore(dir)
        val typed = SpamListOffer("Typed", "https://typed.example.invalid/l", "https://typed.example.invalid/terms")
        store.add(typed)
        val plain = store.exportBackup(includePrivate = false)
        assertFalse((0 until plain.length()).any { plain.getJSONObject(it).optString("url") == typed.url })
        val kept = store.exportBackup(includePrivate = true)
        assertTrue((0 until kept.length()).any { kept.getJSONObject(it).optString("url") == typed.url })
        dir.deleteRecursively()
    }

    // ------------------------- subscription identity (conservative) -------------------------

    @Test
    fun sameIntegerReusedByDifferentSimDropsFailClosed() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_all_default" to "WARN",
            "sms_texts_sim_5_old-a" to "OFF",
            "sms_texts_sim_5_old-b" to "MOVE_TO_BLOCKED",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to "new-b", "old-b" to "new-c"),
            subsHere = emptySet(),
            listsHere = mapOf(URL to "new-b", "https://list.example.org/other" to "new-c"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL), entry("old-b", "https://list.example.org/other"))),
        )
        assertTrue(ok)
        // the SIM changed under the same integer: nothing is transferred, not even per-SIM
        assertNull(r.simOverride(5, "new-b"))
        assertNull(r.simOverride(5, "new-c"))
        assertFalse(prefs.map.keys.any { it.startsWith("sms_texts_sim_") })
        // the explicit OFF still must not come back as an inherited MOVE: all-lines OFF, fail-closed
        assertEquals(TextsChoice.OFF, r.textsChoice("new-b"))
        assertEquals(TextsChoice.OFF, r.inheritedTextsChoice("new-b"))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(5, "new-b"))
        // a choice that is not OFF is dropped without escalation
        assertFalse(prefs.map.containsKey("sms_texts_choice_new-c"))
        assertEquals(TextsChoice.WARN, r.inheritedTextsChoice("new-c"))
    }

    @Test
    fun twoSubsSwappedFollowTheirSimLines() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_sim_1_old-a" to "WARN",
            "sms_texts_sim_2_old-a" to "OFF",
        ))
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to "new-b"),
            subsHere = emptySet(),
            listsHere = mapOf(URL to "new-b"),
            fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
            subRemap = mapOf(1 to 2, 2 to 1),
        )
        assertTrue(ok)
        // the file's sub 1 was SIM line P, which is subscription 2 here: its choice follows the line
        assertEquals(TextsChoice.WARN, r.simOverride(2, "new-b"))
        assertEquals(TextsChoice.WARN, r.effectiveTextsChoiceFor(2, "new-b"))
        // the file's sub 2 was SIM line Q, now subscription 1: its OFF stays per-SIM, never MOVE
        assertEquals(TextsChoice.OFF, r.simOverride(1, "new-b"))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, "new-b"))
        assertEquals(setOf("sms_texts_sim_1_new-b", "sms_texts_sim_2_new-b"),
            prefs.map.keys.filter { it.startsWith("sms_texts_sim_") }.toSet())
        assertFalse(prefs.map.keys.any { it.startsWith("sms_texts_sim_1_old") || it.startsWith("sms_texts_sim_2_old") })
    }

    @Test
    fun secondRestoreIsIdempotentOffNeverBecomesMove() {
        val seed = mapOf(
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
            "sms_texts_sim_9_old-a" to "OFF",
            "sms_texts_choice_old-a" to "WARN",
        )
        fun runOnce(): Map<String, Any?> {
            val (r, prefs) = repo(seed)
            val ok = r.alignTextsKeysAfterSpamRestore(
                restoredIds = mapOf("old-a" to "new-b"),
                subsHere = setOf(1),
                listsHere = mapOf(URL to "new-b"),
                fileSpamPart = JSONArray(listOf(entry("old-a", URL))),
            )
            assertTrue(ok)
            return prefs.map
        }
        val first = runOnce()
        val second = runOnce()
        assertEquals(first, second)
        // the absent SIM's explicit OFF stayed all-lines OFF both times, never an inherited MOVE
        assertEquals("OFF", first["sms_texts_choice_new-b"])
        assertEquals(TextsChoice.OFF, TextsChoice.valueOf(first["sms_texts_choice_new-b"] as String))
        assertNull(first["sms_texts_sim_9_new-b"])
        assertEquals("MOVE_TO_BLOCKED", first["sms_texts_all_default"])
    }

    // ------------------------- plain import never activates filtering -------------------------

    private fun typed(key: String, value: String) = JSONObject().put(key, JSONObject().put("t", "s").put("v", value))

    @Test
    fun plainImportMoveOverExistingOffStaysOff() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_choice_here-list" to "OFF",
            "sms_texts_all_default" to "WARN",
        ))
        val backup = JSONObject().put("settings", typed("sms_texts_choice_old-a", "MOVE_TO_BLOCKED"))
        assertTrue(r.restorePrefs(backup, keepSimHandles = true))
        // the plain file's MOVE never activates over the local OFF
        assertEquals(TextsChoice.OFF, r.textsChoice("here-list"))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, "here-list"))
        assertFalse(prefs.map.containsKey("sms_texts_choice_old-a"))
        assertEquals(TextsChoice.WARN, r.allLineDefault())
        // repeated import stays idempotent: still OFF, never escalated to the file's MOVE
        assertTrue(r.restorePrefs(backup, keepSimHandles = true))
        assertEquals(TextsChoice.OFF, r.textsChoice("here-list"))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, "here-list"))
        assertEquals(TextsChoice.WARN, r.allLineDefault())
    }

    @Test
    fun plainImportNewListTextsOffNotMove() {
        val (r, prefs) = repo(emptyMap())
        val backup = JSONObject().put("settings", typed("sms_texts_choice_old-a", "MOVE_TO_BLOCKED"))
        assertTrue(r.restorePrefs(backup, keepSimHandles = true))
        // a list the plain file brought gets Texts OFF, never the file's MOVE
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, "old-a"))
        assertEquals(TextsChoice.OFF, r.inheritedTextsChoice("old-a"))
        assertFalse(prefs.map.containsKey("sms_texts_choice_old-a"))
    }

    @Test
    fun plainImportWithoutSpamPartPreservesLocalChoices() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_sim_1_here-list" to "OFF",
            "sms_texts_choice_here-list" to "WARN",
        ))
        val backup = JSONObject().put("settings", typed("sms_texts_choice_old-a", "MOVE_TO_BLOCKED"))
        assertTrue(r.restorePrefs(backup, keepSimHandles = true))
        assertEquals(TextsChoice.WARN, r.textsChoice("here-list"))
        assertEquals(TextsChoice.OFF, r.simOverride(1, "here-list"))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, "here-list"))
    }

    @Test
    fun exportImportRoundTripUuidChangeKeepsChoices() {
        // Phone A: choices under the file's list ids, exported through the protected envelope
        // (passphrase file, SIM handles kept) exactly as the manager's sibling spamLists flow does.
        val dir = java.nio.file.Files.createTempDirectory("splitb-envelope").toFile()
        val store = SpamListStore(dir)
        val ownUrl = "https://list.example.org/own"
        store.add(SpamListOffer("Own", ownUrl, "https://example.invalid/terms"))
        val ownId = store.lists.value.first().id
        val (a, _) = repo(mapOf(
            "sms_texts_choice_uuid-a" to "WARN",
            "sms_texts_sim_1_uuid-a" to "MOVE_TO_BLOCKED",
            "sms_texts_choice_$ownId" to "WARN",
            "sms_texts_all_default" to "WARN",
        ))
        val settings = a.exportPrefs(includeSimHandles = true).getJSONObject("settings")
        val spamPart = JSONArray(listOf(
            entry("uuid-a", URL).put("termsAcceptedMs", 1),
            entry(ownId, ownUrl),
        ))
        val payload = JSONObject().put("settings", settings).put("spamLists", spamPart)
        val file = SettingsBackupCodec.encrypt(payload, "passphrase".toCharArray())
        val envelope = SettingsBackupCodec.decrypt(file, "passphrase".toCharArray())

        // Phone B restores the prefs part through the protected restorePrefs branch (raw file
        // Texts values staged, never committed), then the spam-list part gives uuid-a a new id.
        val (b, prefsB) = repo(mapOf(
            "sms_texts_choice_$ownId" to "OFF",
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
        ))
        assertTrue(b.restorePrefs(envelope, keepSimHandles = false, listsInFile = true))
        // interruption safety in the window: prior local choices byte-identical, no raw file value
        assertEquals(TextsChoice.OFF, b.textsChoice(ownId))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, b.allLineDefault())
        assertFalse(prefsB.map.containsKey("sms_texts_choice_uuid-a"))
        assertFalse(prefsB.map.containsKey("sms_texts_sim_1_uuid-a"))
        // the shared resolver textsScan reads sees the prior local default, never the file's raw WARN
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, b.effectiveTextsChoiceFor(1, "uuid-a"))

        assertTrue(store.restoreBackup(envelope.getJSONArray("spamLists"), withPrivate = true))
        val restoredIds = store.restoredIds
        val listsHere = store.lists.value.associate { it.offer.url to it.id }
        val fileTexts = mutableMapOf<String, Any?>()
        for (k in settings.keys()) {
            if (!k.startsWith("sms_texts_")) continue
            fileTexts[k] = settings.getJSONObject(k).opt("v")
        }
        val ok = b.alignTextsKeysAfterSpamRestore(
            restoredIds = restoredIds,
            subsHere = setOf(1),
            listsHere = listsHere,
            fileSpamPart = envelope.getJSONArray("spamLists"),
            subRemap = emptyMap(),
            fileTexts = fileTexts,
            replaceAll = true,
        )
        assertTrue(ok)
        val newId = listsHere[URL]!!
        assertEquals(TextsChoice.WARN, b.textsChoice(newId))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, b.simOverride(1, newId))
        assertFalse(prefsB.map.containsKey("sms_texts_choice_uuid-a"))
        assertFalse(prefsB.map.containsKey("sms_texts_sim_1_uuid-a"))
        // same-ID list keeps its id and the file's choice wins over the local OFF
        assertEquals(TextsChoice.WARN, b.textsChoice(ownId))
        assertEquals(TextsChoice.WARN, b.effectiveTextsChoiceFor(1, ownId))
        // the all-line default is reconstructed from the file, never the local MOVE
        assertEquals(TextsChoice.WARN, b.allLineDefault())
        dir.deleteRecursively()
    }

    @Test
    fun killBetweenStagedRemapAndCommitLeavesPriorLocalChoices() {
        val dir = java.nio.file.Files.createTempDirectory("splitb-kill").toFile()
        val store = SpamListStore(dir)
        val (a, _) = repo(mapOf(
            "sms_texts_choice_uuid-a" to "WARN",
            "sms_texts_sim_1_uuid-a" to "MOVE_TO_BLOCKED",
            "sms_texts_all_default" to "WARN",
        ))
        val settings = a.exportPrefs(includeSimHandles = true).getJSONObject("settings")
        val spamPart = JSONArray(listOf(entry("uuid-a", URL).put("termsAcceptedMs", 1)))
        val payload = JSONObject().put("settings", settings).put("spamLists", spamPart)
        val envelope = SettingsBackupCodec.decrypt(
            SettingsBackupCodec.encrypt(payload, "passphrase".toCharArray()), "passphrase".toCharArray())
        val (b, prefsB) = repo(mapOf(
            "sms_texts_choice_here" to "WARN",
            "sms_texts_sim_1_here" to "MOVE_TO_BLOCKED",
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
        ))
        assertTrue(b.restorePrefs(envelope, keepSimHandles = false, listsInFile = true))
        assertTrue(store.restoreBackup(envelope.getJSONArray("spamLists"), withPrivate = true))
        val restoredIds = store.restoredIds
        val listsHere = store.lists.value.associate { it.offer.url to it.id }
        val fileTexts = mutableMapOf<String, Any?>()
        for (k in settings.keys()) {
            if (!k.startsWith("sms_texts_")) continue
            fileTexts[k] = settings.getJSONObject(k).opt("v")
        }
        val before = HashMap(prefsB.map)
        val newId = listsHere[URL]!!
        // the staged window: the shared Texts resolver textsScan reads sees the prior local choices
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, b.effectiveTextsChoiceFor(1, newId))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, b.effectiveTextsChoiceFor(1, "here"))
        textsRemapBeforeCommit = { error("killed between stage and commit") }
        try {
            val thrown = runCatching {
                b.alignTextsKeysAfterSpamRestore(
                    restoredIds = restoredIds,
                    subsHere = setOf(1),
                    listsHere = listsHere,
                    fileSpamPart = envelope.getJSONArray("spamLists"),
                    subRemap = emptyMap(),
                    fileTexts = fileTexts,
                    replaceAll = true,
                )
            }
            assertTrue("kill must abort before the commit", thrown.isFailure)
        } finally {
            textsRemapBeforeCommit = null
        }
        // death between stage and commit: prior local choices byte-identical, never raw file values
        assertEquals(before, HashMap(prefsB.map))
        assertEquals(TextsChoice.WARN, b.textsChoice("here"))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, b.simOverride(1, "here"))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, b.allLineDefault())
        assertEquals(TextsChoice.OFF, b.textsChoice(newId))
        assertFalse(prefsB.map.containsKey("sms_texts_choice_uuid-a"))
        dir.deleteRecursively()
    }

    @Test
    fun failedCommitBetweenStageAndCommitLeavesPriorLocalChoices() {
        val dir = java.nio.file.Files.createTempDirectory("splitb-fail").toFile()
        val store = SpamListStore(dir)
        val (a, _) = repo(mapOf(
            "sms_texts_choice_uuid-a" to "WARN",
            "sms_texts_all_default" to "WARN",
        ))
        val settings = a.exportPrefs(includeSimHandles = true).getJSONObject("settings")
        val spamPart = JSONArray(listOf(entry("uuid-a", URL).put("termsAcceptedMs", 1)))
        val payload = JSONObject().put("settings", settings).put("spamLists", spamPart)
        val envelope = SettingsBackupCodec.decrypt(
            SettingsBackupCodec.encrypt(payload, "passphrase".toCharArray()), "passphrase".toCharArray())
        val (b, prefsB) = repo(mapOf(
            "sms_texts_choice_here" to "WARN",
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
        ))
        assertTrue(b.restorePrefs(envelope, keepSimHandles = false, listsInFile = true))
        assertTrue(store.restoreBackup(envelope.getJSONArray("spamLists"), withPrivate = true))
        val restoredIds = store.restoredIds
        val listsHere = store.lists.value.associate { it.offer.url to it.id }
        val fileTexts = mutableMapOf<String, Any?>()
        for (k in settings.keys()) {
            if (!k.startsWith("sms_texts_")) continue
            fileTexts[k] = settings.getJSONObject(k).opt("v")
        }
        val before = HashMap(prefsB.map)
        val undo = PrefsCheckpoint(prefsB)
        prefsB.failCommits = 1
        val ok = b.alignTextsKeysAfterSpamRestore(
            restoredIds = restoredIds,
            subsHere = setOf(1),
            listsHere = listsHere,
            fileSpamPart = envelope.getJSONArray("spamLists"),
            subRemap = emptyMap(),
            fileTexts = fileTexts,
            replaceAll = true,
        )
        assertFalse("the failed commit must surface", ok)
        assertEquals(0, prefsB.failCommits)
        // the restore transaction undoes the store exactly like RestoreTransaction.run would
        undo.rollback()
        // failure between stage and commit: prior local choices byte-identical, effective prior/OFF
        assertEquals(before, HashMap(prefsB.map))
        assertEquals(TextsChoice.WARN, b.textsChoice("here"))
        assertEquals(TextsChoice.OFF, b.textsChoice(listsHere[URL]!!))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, b.allLineDefault())
        dir.deleteRecursively()
    }

    @Test
    fun newPlainListUnderLocalDefaultMoveStaysSafeTextsOff() {
        val (r, prefs) = repo(mapOf("sms_texts_all_default" to "MOVE_TO_BLOCKED"))
        val newUrl = "https://list.example.org/newplain"
        val hereId = "plain-new-uuid"
        val ok = r.alignTextsKeysAfterSpamRestore(
            restoredIds = mapOf("old-a" to hereId),
            subsHere = setOf(1),
            listsHere = mapOf(newUrl to hereId),
            fileSpamPart = JSONArray(listOf(entry("old-a", newUrl))),
            subRemap = emptyMap(),
            fileTexts = emptyMap(),
            replaceAll = false,
            plainNewUrls = setOf(newUrl),
        )
        assertTrue(ok)
        // the plain file's new list stays safe Texts OFF under the local all-line default MOVE
        assertEquals(TextsChoice.OFF, r.textsChoice(hereId))
        assertEquals(TextsChoice.OFF, r.effectiveTextsChoiceFor(1, hereId))
        assertEquals(TextsChoice.OFF, r.inheritedTextsChoice(hereId))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, r.allLineDefault())
        assertTrue(prefs.map.containsKey("sms_texts_choice_$hereId"))
        assertEquals("OFF", prefs.map["sms_texts_choice_$hereId"])
    }

    // ES958 repair-review regression: the screening remap rewrites only
    // rows the file imported; local-only rows keep their choices even
    // when the file carries no SIM proof at all.
    @Test
    fun screeningRemapLeavesLocalRowsAlone() {
        val encoded = org.evensteven.phone.screening.ScreeningActions()
            .with("sim:1", org.evensteven.phone.screening.CallRule.HIDDEN, org.evensteven.phone.screening.CallAction.REJECT)
            .with("sip:a", org.evensteven.phone.screening.CallRule.HIDDEN, org.evensteven.phone.screening.CallAction.TONE)
            .encode()
        val (r, prefs) = repo(mapOf("screening_actions" to encoded))

        // No imported lines (absent part): byte-identical.
        assertTrue(r.remapScreeningAfterRestore(emptySet(), emptyMap(), emptySet(), false, emptySet()))
        assertEquals(encoded, prefs.map["screening_actions"])

        // Only sim:1 imported, unproven: it drops; the local sip row stays.
        assertTrue(r.remapScreeningAfterRestore(emptySet(), emptyMap(), emptySet(), false, setOf("sim:1")))
        val after = org.evensteven.phone.screening.ScreeningActions.decode(prefs.map["screening_actions"] as String)
        assertEquals(null, after.choices["sim:1"])
        assertEquals(org.evensteven.phone.screening.CallAction.TONE, after.actionFor("sip:a", org.evensteven.phone.screening.CallRule.HIDDEN))
    }

    // ES958 repair: removing a list takes its Texts keys with it, so a
    // future list never inherits the removed list's choices.
    @Test
    fun removingAListRemovesItsTextsKeysAndKeepsOtherLists() {
        val (r, prefs) = repo(mapOf(
            "sms_texts_choice_gone" to "MOVE_TO_BLOCKED",
            "sms_texts_sim_1_gone" to "OFF",
            "sms_texts_sim_2_gone" to "WARN",
            "sms_texts_choice_keep" to "SILENT",
            "sms_texts_sim_1_keep" to "OFF",
            "unrelated" to "x",
        ))
        r.removeTextsChoicesForList("gone")
        assertEquals(
            setOf("sms_texts_choice_keep", "sms_texts_sim_1_keep", "unrelated"),
            prefs.map.keys,
        )
    }
}
