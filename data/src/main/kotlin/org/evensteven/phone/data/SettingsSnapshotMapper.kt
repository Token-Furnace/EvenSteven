package org.evensteven.phone.data

import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.ContactListStyle
import org.evensteven.phone.model.ContactSortBy
import org.evensteven.phone.model.ContactNameFormat
import org.evensteven.phone.model.ContactsRecentsDisplaySettings
import org.evensteven.phone.model.GroupRepeatCalls
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice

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
     * [captionsDefault] injects the build-type default for the captions toggle
     * from :app (module boundary); an explicit stored value always wins over it.
     *
     * Absent keys, null values and values of an unexpected type all resolve to
     * the same defaults used before this mapper existed. No cross-type coercion
     * is applied (for example, the string "true" does not become `true`).
     */
    fun map(
        values: Map<String, Any?>,
        themeMode: ThemeMode = ThemeMode.SYSTEM,
        captionsDefault: Boolean = false
    ): AppSettings {
        val pushEnabled = values.boolean(KEY_PUSH_ENABLED, false)
        val pushMode = values.enum(KEY_PUSH_MODE, PushMode.UNIFIED_PUSH)
        val pushWakeChoice = values.enumOrNull<PushWakeChoice>(KEY_PUSH_WAKE_CHOICE)
            ?: PushWakeChoice.fromLegacy(pushEnabled, pushMode)
        return AppSettings(
        themeMode = themeMode,
        dynamicColor = values.boolean(KEY_DYNAMIC_COLOR, true),
        forceEmergencyViaSim = values.boolean(KEY_FORCE_EMERGENCY_SIM, true),
        emergencyNoSimLine = CallLineId.fromStorageKey(values.stringOrNull(KEY_EMERGENCY_NO_SIM_LINE)?.ifBlank{null}),
        emergencyLineFailLine = CallLineId.fromStorageKey(values.stringOrNull(KEY_EMERGENCY_LINE_FAIL_LINE)?.ifBlank{null}),
        emergencyAllowUnencrypted = values.boolean(KEY_EMERGENCY_ALLOW_UNENCRYPTED, true),
        emergencyAllowPathSkip = values.boolean(KEY_EMERGENCY_ALLOW_PATH_SKIP, true),
        listTapBehavior = values.enum(KEY_LIST_TAP_BEHAVIOR, ListTapBehavior.SMART_REMEMBER),
        dialpadCallButtonMode = values.enum(KEY_DIALPAD_BUTTON_MODE, DialpadCallButtonMode.SELECTED_LINE),
        dialpadSkin = values.enum(KEY_DIALPAD_SKIN, DialpadSkin.MATERIAL_PILLS),
        openDialpadOnStart = values.boolean(KEY_OPEN_DIALPAD_ON_START, false),
        audioCodecPreferences = AudioCodecInfo.parsePreferences(values.stringOrNull(KEY_AUDIO_CODECS)),
        selectedLineId = CallLineId.fromStorageKey(values.stringOrNull(KEY_SELECTED_LINE)),
        hasEverSelectedLine = values.boolean(KEY_HAS_EVER_SELECTED, false),
        batteryExemptionAsked = values.boolean(KEY_BATTERY_EXEMPTION_ASKED, false),
        lastMessageSenderId = values.stringOrNull(KEY_LAST_MESSAGE_SENDER)?.ifBlank { null },
        autoStartSipOnBoot = values.boolean(KEY_AUTO_START_BOOT, true),
        nothingGlyphEnabled = values.boolean(KEY_GLYPH_ENABLED, true),
        customRingbackEnabled = values.boolean(KEY_RINGBACK_ENABLED, false),
        customRingbackPath = values.stringOrNull(KEY_RINGBACK_PATH),
        customRingbackName = values.stringOrNull(KEY_RINGBACK_NAME),
        embeddedTailscaleEnabled = values.boolean(KEY_EMBEDDED_TS_ENABLED, false),
        embeddedTailscaleHostname = values.string(KEY_EMBEDDED_TS_HOSTNAME, "evensteven")
            .ifBlank { "evensteven" },
        embeddedTailscaleControlUrl = values.string(KEY_EMBEDDED_TS_CONTROL_URL, ""),
        pushEnabled = pushEnabled,
        pushMode = pushMode,
        pushDistributorPackage = values.string(KEY_PUSH_DISTRIBUTOR, ""),
        pushUnifiedEndpoint = values.string(
            perDistributorEndpointKey(values.string(KEY_PUSH_DISTRIBUTOR, "")),
            values.string(KEY_PUSH_UNIFIED_ENDPOINT, "")
        ),
        pushNtfyServerUrl = values.string(KEY_PUSH_NTFY_SERVER_URL, "https://ntfy.sh")
            .ifBlank { "https://ntfy.sh" },
        pushNtfyTopic = values.string(KEY_PUSH_NTFY_TOPIC, ""),
        pushRfc8599Enabled = values.boolean(KEY_PUSH_RFC8599, false),
        pushWebPushEncrypted = values.boolean(KEY_PUSH_WEBPUSH, false),
        recordingConsentEnabled = values.boolean(KEY_RECORDING_CONSENT, false),
        captionsEnabled = values.boolean(KEY_CAPTIONS, captionsDefault),
        slowPhoneCaptions = SlowPhoneCaptions.fromStorage(values.stringOrNull(KEY_SLOW_PHONE_CAPTIONS)),
        smsSavedSendersOnly = values.boolean(KEY_SMS_SAVED_SENDERS_ONLY, false),
        sipEngineChoiceRaw = values.stringOrNull(KEY_SIP_ENGINE_CHOICE),
        fsiExplainerDismissed = values.boolean(KEY_FSI_EXPLAINER_DISMISSED, false),
        transcriptTapEnabled = values.boolean(KEY_TRANSCRIPT_TAP, false),
        pushWakeChoice = pushWakeChoice,
        debugEventStreamEnabled = values.boolean(KEY_DEBUG_EVENT_STREAM, false),
        contactsRecentsDisplay = ContactsRecentsDisplaySettings(
            contactListStyle = values.enum(KEY_CONTACTS_RECENTS_CONTACT_LIST, ContactListStyle.PERSON),
            sortContactsBy = values.enum(KEY_CONTACTS_RECENTS_SORT_BY, ContactSortBy.FIRST_NAME),
            nameFormat = values.enum(KEY_CONTACTS_RECENTS_NAME_FORMAT, ContactNameFormat.FIRST_NAME_FIRST),
            groupRepeatCalls = values.enum(KEY_CONTACTS_RECENTS_GROUP_REPEAT_CALLS, GroupRepeatCalls.ON)
        )
        )
    }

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

    /**
     * Returns the stored enum name when present and recognized; otherwise null.
     * Unlike [enum], this does not fall back to a default, so callers can
     * distinguish "absent/unknown" from an explicit stored value.
     */
    private inline fun <reified T : Enum<T>> Map<String, Any?>.enumOrNull(key: String): T? {
        val raw = this[key] as? String ?: return null
        return runCatching { enumValueOf<T>(raw) }.getOrNull()
    }

    const val KEY_DYNAMIC_COLOR = "dynamic_color"
    const val KEY_FORCE_EMERGENCY_SIM = "force_emergency_via_sim"
    const val KEY_EMERGENCY_NO_SIM_LINE = "emergency_no_sim_line_key"
    const val KEY_EMERGENCY_LINE_FAIL_LINE = "emergency_line_fail_line_key"
    const val KEY_EMERGENCY_ALLOW_UNENCRYPTED = "emergency_allow_unencrypted"
    const val KEY_EMERGENCY_ALLOW_PATH_SKIP = "emergency_allow_path_skip"
    const val KEY_LIST_TAP_BEHAVIOR = "list_tap_behavior"
    const val KEY_DIALPAD_BUTTON_MODE = "dialpad_call_button_mode"
    const val KEY_DIALPAD_SKIN = "dialpad_skin"
    const val KEY_OPEN_DIALPAD_ON_START = "open_dialpad_on_start"
    const val KEY_AUDIO_CODECS = "sip_audio_codecs"
    const val KEY_SELECTED_LINE = "selected_line_key"
    const val KEY_HAS_EVER_SELECTED = "has_ever_selected_line"
    const val KEY_BATTERY_EXEMPTION_ASKED = "battery_exemption_asked"
    const val KEY_LAST_MESSAGE_SENDER = "last_message_sender_id"
    const val KEY_AUTO_START_BOOT = "auto_start_sip_boot"
    const val KEY_GLYPH_ENABLED = "nothing_glyph_enabled"
    const val KEY_RINGBACK_ENABLED = "custom_ringback_enabled"
    const val KEY_RINGBACK_PATH = "custom_ringback_path"
    const val KEY_RINGBACK_NAME = "custom_ringback_name"
    const val KEY_EMBEDDED_TS_ENABLED = "embedded_ts_enabled"
    const val KEY_EMBEDDED_TS_HOSTNAME = "embedded_ts_hostname"
    const val KEY_EMBEDDED_TS_CONTROL_URL = "embedded_ts_control_url"
    const val KEY_PUSH_ENABLED = "push_enabled"
    const val KEY_PUSH_MODE = "push_mode"
    const val KEY_PUSH_WAKE_CHOICE = "push_wake_choice"
    const val KEY_PUSH_DISTRIBUTOR = "push_distributor_pkg"
    const val KEY_PUSH_UNIFIED_ENDPOINT = "push_unified_endpoint"

    /** Per-distributor endpoint key; legacy single value stays the fallback. */
    fun perDistributorEndpointKey(distributorPackage: String): String =
        if (distributorPackage.isBlank()) KEY_PUSH_UNIFIED_ENDPOINT else "push_unified_endpoint:$distributorPackage"
    const val KEY_PUSH_NTFY_SERVER_URL = "push_ntfy_server_url"
    const val KEY_PUSH_NTFY_TOPIC = "push_ntfy_topic"
    const val KEY_PUSH_RFC8599 = "push_rfc8599_enabled"
    const val KEY_PUSH_WEBPUSH = "push_webpush_encrypted"
    const val KEY_RECORDING_CONSENT = "recording_consent_enabled"
    const val KEY_CAPTIONS = "captions_enabled"
    const val KEY_SLOW_PHONE_CAPTIONS = "slow_phone_captions"
    const val KEY_CAPTION_SPEED = "caption_speed"
    const val KEY_CAPTION_SPEED_KEY = "caption_speed_engine_key"
    const val KEY_CAPTION_CALLS_BEHIND = "caption_calls_behind"
    const val KEY_SMS_SAVED_SENDERS_ONLY = "sms_saved_senders_only"
    const val KEY_SIP_ENGINE_CHOICE = "sip_engine_choice"
    const val KEY_FSI_EXPLAINER_DISMISSED = "fsi_explainer_dismissed"
    const val KEY_TRANSCRIPT_TAP = "transcript_tap_enabled"
    const val KEY_DEBUG_EVENT_STREAM = "debug_event_stream_enabled"
    const val KEY_CONTACTS_RECENTS_CONTACT_LIST = "contacts_recents_contact_list"
    const val KEY_CONTACTS_RECENTS_SORT_BY = "contacts_recents_sort_by"
    const val KEY_CONTACTS_RECENTS_NAME_FORMAT = "contacts_recents_name_format"
    const val KEY_CONTACTS_RECENTS_GROUP_REPEAT_CALLS = "contacts_recents_group_repeat_calls"
}
