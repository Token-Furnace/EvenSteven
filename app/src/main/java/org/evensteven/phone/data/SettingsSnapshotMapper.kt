package org.evensteven.phone.data

import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.push.PushMode

/**
 * Pure decoder from the persisted settings key/value map to [AppSettings].
 *
 * This object intentionally performs no I/O and has no Android imports: callers
 * hand it an already-read key/value map. Preference
 * keys, defaults, type coercions and fallbacks mirror the values that
 * `SettingsRepository` historically decoded inline, including the verbatim
 * [AppSettings.sipEngineChoiceRaw] value.
 *
 * Write/encode paths remain in `SettingsRepository`.
 */
object SettingsSnapshotMapper {

    /**
     * Builds a snapshot from [values]. [themeMode] comes from the shell
     * preference store rather than the settings map, so the caller supplies it.
     *
     * Absent keys, null values and values of an unexpected type all resolve to
     * the same defaults used before this mapper existed. No cross-type coercion
     * is applied (for example, the string "true" does not become `true`).
     */
    fun map(
        values: Map<String, Any?>,
        themeMode: ThemeMode = ThemeMode.SYSTEM
    ): AppSettings = AppSettings(
        themeMode = themeMode,
        dynamicColor = values.boolean(KEY_DYNAMIC_COLOR, true),
        forceEmergencyViaSim = values.boolean(KEY_FORCE_EMERGENCY_SIM, true),
        listTapBehavior = values.enum(KEY_LIST_TAP_BEHAVIOR, ListTapBehavior.SMART_REMEMBER),
        dialpadCallButtonMode = values.enum(KEY_DIALPAD_BUTTON_MODE, DialpadCallButtonMode.SELECTED_LINE),
        dialpadSkin = values.enum(KEY_DIALPAD_SKIN, DialpadSkin.MATERIAL_PILLS),
        openDialpadOnStart = values.boolean(KEY_OPEN_DIALPAD_ON_START, false),
        audioCodecPreferences = AudioCodecInfo.parsePreferences(values.stringOrNull(KEY_AUDIO_CODECS)),
        selectedLineId = CallLineId.fromStorageKey(values.stringOrNull(KEY_SELECTED_LINE)),
        hasEverSelectedLine = values.boolean(KEY_HAS_EVER_SELECTED, false),
        autoStartSipOnBoot = values.boolean(KEY_AUTO_START_BOOT, true),
        nothingGlyphEnabled = values.boolean(KEY_GLYPH_ENABLED, true),
        customRingbackEnabled = values.boolean(KEY_RINGBACK_ENABLED, false),
        customRingbackPath = values.stringOrNull(KEY_RINGBACK_PATH),
        customRingbackName = values.stringOrNull(KEY_RINGBACK_NAME),
        embeddedTailscaleEnabled = values.boolean(KEY_EMBEDDED_TS_ENABLED, false),
        embeddedTailscaleHostname = values.string(KEY_EMBEDDED_TS_HOSTNAME, "evensteven")
            .ifBlank { "evensteven" },
        embeddedTailscaleControlUrl = values.string(KEY_EMBEDDED_TS_CONTROL_URL, ""),
        pushEnabled = values.boolean(KEY_PUSH_ENABLED, false),
        pushMode = values.enum(KEY_PUSH_MODE, PushMode.UNIFIED_PUSH),
        pushDistributorPackage = values.string(KEY_PUSH_DISTRIBUTOR, ""),
        pushUnifiedEndpoint = values.string(KEY_PUSH_UNIFIED_ENDPOINT, ""),
        pushNtfyServerUrl = values.string(KEY_PUSH_NTFY_SERVER_URL, "https://ntfy.sh")
            .ifBlank { "https://ntfy.sh" },
        pushNtfyTopic = values.string(KEY_PUSH_NTFY_TOPIC, ""),
        pushRfc8599Enabled = values.boolean(KEY_PUSH_RFC8599, false),
        pushWebPushEncrypted = values.boolean(KEY_PUSH_WEBPUSH, false),
        recordingConsentEnabled = values.boolean(KEY_RECORDING_CONSENT, false),
        smsSavedSendersOnly = values.boolean(KEY_SMS_SAVED_SENDERS_ONLY, false),
        sipEngineChoiceRaw = values.stringOrNull(KEY_SIP_ENGINE_CHOICE),
        fsiExplainerDismissed = values.boolean(KEY_FSI_EXPLAINER_DISMISSED, false)
    )

    private fun Map<String, Any?>.boolean(key: String, default: Boolean): Boolean =
        this[key] as? Boolean ?: default

    private fun Map<String, Any?>.string(key: String, default: String): String =
        this[key] as? String ?: default

    private fun Map<String, Any?>.stringOrNull(key: String): String? =
        this[key] as? String

    /**
     * Mirrors the original `runCatching { valueOf(getString(key, default.name)) }`
     * behaviour: unknown names, blanks and wrong-typed values fall back to
     * [default] rather than being coerced.
     */
    private inline fun <reified T : Enum<T>> Map<String, Any?>.enum(key: String, default: T): T {
        val raw = this[key] as? String ?: default.name
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(default)
    }

    internal const val KEY_DYNAMIC_COLOR = "dynamic_color"
    internal const val KEY_FORCE_EMERGENCY_SIM = "force_emergency_via_sim"
    internal const val KEY_LIST_TAP_BEHAVIOR = "list_tap_behavior"
    internal const val KEY_DIALPAD_BUTTON_MODE = "dialpad_call_button_mode"
    internal const val KEY_DIALPAD_SKIN = "dialpad_skin"
    internal const val KEY_OPEN_DIALPAD_ON_START = "open_dialpad_on_start"
    internal const val KEY_AUDIO_CODECS = "sip_audio_codecs"
    internal const val KEY_SELECTED_LINE = "selected_line_key"
    internal const val KEY_HAS_EVER_SELECTED = "has_ever_selected_line"
    internal const val KEY_AUTO_START_BOOT = "auto_start_sip_boot"
    internal const val KEY_GLYPH_ENABLED = "nothing_glyph_enabled"
    internal const val KEY_RINGBACK_ENABLED = "custom_ringback_enabled"
    internal const val KEY_RINGBACK_PATH = "custom_ringback_path"
    internal const val KEY_RINGBACK_NAME = "custom_ringback_name"
    internal const val KEY_EMBEDDED_TS_ENABLED = "embedded_ts_enabled"
    internal const val KEY_EMBEDDED_TS_HOSTNAME = "embedded_ts_hostname"
    internal const val KEY_EMBEDDED_TS_CONTROL_URL = "embedded_ts_control_url"
    internal const val KEY_PUSH_ENABLED = "push_enabled"
    internal const val KEY_PUSH_MODE = "push_mode"
    internal const val KEY_PUSH_DISTRIBUTOR = "push_distributor_pkg"
    internal const val KEY_PUSH_UNIFIED_ENDPOINT = "push_unified_endpoint"
    internal const val KEY_PUSH_NTFY_SERVER_URL = "push_ntfy_server_url"
    internal const val KEY_PUSH_NTFY_TOPIC = "push_ntfy_topic"
    internal const val KEY_PUSH_RFC8599 = "push_rfc8599_enabled"
    internal const val KEY_PUSH_WEBPUSH = "push_webpush_encrypted"
    internal const val KEY_RECORDING_CONSENT = "recording_consent_enabled"
    internal const val KEY_SMS_SAVED_SENDERS_ONLY = "sms_saved_senders_only"
    internal const val KEY_SIP_ENGINE_CHOICE = "sip_engine_choice"
    internal const val KEY_FSI_EXPLAINER_DISMISSED = "fsi_explainer_dismissed"
}