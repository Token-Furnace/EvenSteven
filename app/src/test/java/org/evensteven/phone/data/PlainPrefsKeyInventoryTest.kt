package org.evensteven.phone.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 AREA5 residual plain-prefs key inventory (builders reconciliation):
 * the FULL key inventory of a plain settings export (exportPrefs(false)) -
 * every key that can ride the settings prefs file - with its plain disposition.
 * Proves: selected_line_key SIM handles ABSENT (valid SIP retained, SIM handle
 * and malformed raw handles stripped), the DEVICE_ONLY set complete (every
 * device-only key, push_up_token included per-distributor, absent from plain
 * AND protected exports), exportPrefsBase(includeSimHandles=false) complete
 * (every non-device key present unless SIM-handle-gated), the per-SIM Texts
 * overrides left out with their explicit OFF escalated to the list's all-lines
 * OFF, the lookup consent choices stripped from screening_actions in every
 * export, and the smsScreening part exported whole. Made-up identities only.
 */
class PlainPrefsKeyInventoryTest {

    private class FakePrefs(seed: Map<String, Any?>) : SharedPreferences {
        val map = LinkedHashMap<String, Any?>(seed)
        override fun getAll(): Map<String, *> = map.toMap()
        override fun getString(key: String, defValue: String?): String? {
            val v = map[key]
            if (v == null) return defValue
            if (v !is String) throw ClassCastException("wrong type")
            return v
        }
        override fun getBoolean(key: String, defValue: Boolean): Boolean = defValue
        override fun getInt(key: String, defValue: Int): Int = defValue
        override fun getLong(key: String, defValue: Long): Long = defValue
        override fun getFloat(key: String, defValue: Float): Float = defValue
        override fun getStringSet(key: String, defValue: MutableSet<String>?): MutableSet<String>? = defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor(map)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

    private class FakeEditor(private val map: LinkedHashMap<String, Any?>) : SharedPreferences.Editor {
        private val puts = LinkedHashMap<String, Any?>()
        private val removes = mutableSetOf<String>()
        override fun putString(key: String, value: String?) = apply { puts[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
        override fun putInt(key: String, value: Int) = apply { puts[key] = value }
        override fun putLong(key: String, value: Long) = apply { puts[key] = value }
        override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
        override fun putStringSet(key: String, value: MutableSet<String>?) = apply { puts[key] = value }
        override fun remove(key: String) = apply { removes.add(key) }
        override fun clear() = apply { }
        override fun commit(): Boolean { puts.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }; removes.forEach { map.remove(it) }; return true }
        override fun apply() { commit() }
    }

    private fun repo(seed: Map<String, Any?>): SettingsRepository {
        val prefs = FakePrefs(seed)
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "evensteven_settings") prefs else FakePrefs(emptyMap())
        }
        return SettingsRepository(context)
    }

    private fun settingsKeys(backup: JSONObject): Set<String> =
        backup.optJSONObject("settings")?.keys()?.asSequence()?.toSet() ?: emptySet()

    private fun smsKeys(backup: JSONObject): Set<String> =
        backup.optJSONObject("smsScreening")?.keys()?.asSequence()?.toSet() ?: emptySet()

    private val lookupConsent = ScreeningActions()
        .with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN)
        .encode()

    /** Every static settings-prefs key the app writes (mapper consts + codec + texts), made-up values. */
    private fun fullSeed(selected: String): Map<String, Any?> = mutableMapOf(
        "dynamic_color" to true,
        "force_emergency_via_sim" to false,
        "list_tap_behavior" to "tap",
        "dialpad_call_button_mode" to "mode",
        "dialpad_skin" to "skin",
        "open_dialpad_on_start" to false,
        "sip_audio_codecs" to "codecs",
        "selected_line_key" to selected,
        "has_ever_selected_line" to true,
        "last_message_sender_id" to "sender",
        "auto_start_sip_boot" to true,
        "nothing_glyph_enabled" to false,
        "embedded_ts_enabled" to true,
        "embedded_ts_hostname" to "h",
        "embedded_ts_control_url" to "u",
        "push_enabled" to true,
        "push_mode" to "mode",
        "push_wake_choice" to "wake",
        "push_distributor_pkg" to "pkg",
        "push_unified_endpoint" to "ep",
        "push_unified_endpoint:other" to "ep2",
        "push_ntfy_server_url" to "u",
        "push_ntfy_topic" to "t",
        "push_rfc8599_enabled" to false,
        "push_webpush_encrypted" to false,
        "recording_consent_enabled" to false,
        "captions_enabled" to false,
        "captions_engine" to "eng",
        "sms_saved_senders_only" to false,
        "sip_engine_choice" to "eng",
        "fsi_explainer_dismissed" to false,
        "transcript_tap_enabled" to false,
        "debug_event_stream_enabled" to false,
        "screening_enabled" to true,
        "screening_actions" to lookupConsent,
        "screening_reject_unknown" to false,
        "screening_reject_withheld" to false,
        "screening_foreign_prefixes" to "pref",
        "screening_explicit_deny" to "deny",
        "screening_explicit_allow" to "allow",
        "screening_allowed_countries" to "US",
        "screening_reject_scam_codes" to false,
        "screening_scam_code_exceptions" to "ex",
        "sms_texts_all_default" to "OFF",
        "sms_texts_choice_listA" to "WARN",
        "sms_texts_sim_1_listA" to "OFF",
        "sms_texts_sim_2_listB" to "OFF",
        // device-only keys: must never leave in any export
        "slow_phone_captions" to true,
        "caption_speed" to 1.5f,
        "caption_speed_engine_key" to "k",
        "caption_calls_behind" to 2,
        "push_up_token" to "tok",
        "push_up_token:pkg" to "tok2",
        "custom_ringback_enabled" to false,
        "custom_ringback_path" to "p",
        "custom_ringback_name" to "n",
        "embedded_ts_restored_signin_pending" to false,
        "last_emergency_call_ms" to 1L,
    )

    private val deviceOnly = setOf(
        "slow_phone_captions", "caption_speed", "caption_speed_engine_key", "caption_calls_behind",
        "push_up_token", "push_up_token:pkg", "custom_ringback_enabled", "custom_ringback_path",
        "custom_ringback_name", "embedded_ts_restored_signin_pending", "last_emergency_call_ms",
    )

    private val simTexts = setOf("sms_texts_sim_1_listA", "sms_texts_sim_2_listB")

    @Test
    fun plainExportFullInventorySipSelectedRetained() {
        val seed = fullSeed("sip:acct-9")
        val plain = repo(seed).exportPrefs(false)
        val keys = settingsKeys(plain)
        val escalated = setOf("sms_texts_choice_listB")
        val expected = seed.keys - deviceOnly - simTexts + escalated
        assertEquals(expected, keys)
        assertEquals("sip:acct-9", plain.optJSONObject("settings")?.optJSONObject("selected_line_key")?.optString("v"))
        // the escalated OFF of dropped per-SIM overrides lands on the list cells
        assertEquals("OFF", plain.optJSONObject("settings")?.optJSONObject("sms_texts_choice_listA")?.optString("v"))
        assertEquals("OFF", plain.optJSONObject("settings")?.optJSONObject("sms_texts_choice_listB")?.optString("v"))
    }

    @Test
    fun plainExportSelectedSimHandleAbsent() {
        for (raw in listOf("sim:pkg|cls|h1", "sim2:garbage", "sim2:4:pkg", "sim:", "sim2:")) {
            val seed = fullSeed(raw)
            val plain = repo(seed).exportPrefs(false)
            val keys = settingsKeys(plain)
            val escalated = setOf("sms_texts_choice_listB")
            val expected = seed.keys - deviceOnly - simTexts - setOf("selected_line_key") + escalated
            assertEquals("raw=$raw", expected, keys)
            assertFalse("raw=$raw selected absent", plain.optJSONObject("settings")?.has("selected_line_key") ?: true)
        }
    }

    @Test
    fun plainExportDeviceOnlyCompleteAbsentEvenProtected() {
        val seed = fullSeed("sip:acct-9")
        val plain = repo(seed).exportPrefs(false)
        val prot = repo(seed).exportPrefs(true)
        for (k in deviceOnly) {
            assertFalse("plain device-only absent $k", settingsKeys(plain).contains(k))
            assertFalse("protected device-only absent $k", settingsKeys(prot).contains(k))
        }
    }

    @Test
    fun lookupConsentChoicesStrippedEveryExport() {
        val seed = fullSeed("sip:acct-9")
        val plain = repo(seed).exportPrefs(false)
        val prot = repo(seed).exportPrefs(true)
        val plainActions = plain.optJSONObject("settings")?.optJSONObject("screening_actions")?.optString("v") ?: ""
        val protActions = prot.optJSONObject("settings")?.optJSONObject("screening_actions")?.optString("v") ?: ""
        assertFalse("plain lookup consent stripped", plainActions.contains("scamcallcheck"))
        assertFalse("protected lookup consent stripped", protActions.contains("scamcallcheck"))
        assertTrue("plain actions key retained", settingsKeys(plain).contains("screening_actions"))
    }

    @Test
    fun protectedExportKeepsSimHandleSelectedAndSimTexts() {
        val seed = fullSeed("sim:pkg|cls|h1")
        val prot = repo(seed).exportPrefs(true)
        val keys = settingsKeys(prot)
        assertTrue(keys.contains("selected_line_key"))
        assertTrue(keys.contains("sms_texts_sim_1_listA"))
        assertEquals("sim:pkg|cls|h1", prot.optJSONObject("settings")?.optJSONObject("selected_line_key")?.optString("v"))
    }

    @Test
    fun smsScreeningPartExportedWholePlain() {
        val smsSeed = mapOf(
            "sms_screening_enabled" to true,
            "sms_screening_reject_unknown" to false,
            "sms_screening_reject_withheld" to false,
            "sms_screening_foreign_prefixes" to "pref",
            "sms_screening_explicit_deny" to "deny",
            "sms_screening_explicit_allow" to "allow",
            "sms_screening_keyword_rules" to "rules",
        )
        val prefs = FakePrefs(smsSeed)
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "evensteven_sms_screening") prefs else FakePrefs(emptyMap())
        }
        val plain = SettingsRepository(context).exportPrefs(false)
        assertEquals(smsSeed.keys, smsKeys(plain))
    }
}
