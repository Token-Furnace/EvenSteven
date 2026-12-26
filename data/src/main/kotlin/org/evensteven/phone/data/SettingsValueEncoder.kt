package org.evensteven.phone.data

import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.ContactListStyle
import org.evensteven.phone.model.ContactSortBy
import org.evensteven.phone.model.ContactNameFormat
import org.evensteven.phone.model.GroupRepeatCalls
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice

/**
 * Pure write-side encoding of settings values into their persisted form.
 *
 * Keeps the exact string/boolean representations used by [SettingsRepository]
 * without depending on Android or SharedPreferences. Storage keys are
 * single-sourced from [SettingsSnapshotMapper] (the decode counterpart)
 * so encode/decode can never drift apart.
 */
object SettingsValueEncoder {

    const val KEY_DYNAMIC_COLOR = SettingsSnapshotMapper.KEY_DYNAMIC_COLOR
    const val KEY_FORCE_EMERGENCY_SIM = SettingsSnapshotMapper.KEY_FORCE_EMERGENCY_SIM
    const val KEY_LIST_TAP_BEHAVIOR = SettingsSnapshotMapper.KEY_LIST_TAP_BEHAVIOR
    const val KEY_DIALPAD_BUTTON_MODE = SettingsSnapshotMapper.KEY_DIALPAD_BUTTON_MODE
    const val KEY_DIALPAD_SKIN = SettingsSnapshotMapper.KEY_DIALPAD_SKIN
    const val KEY_OPEN_DIALPAD_ON_START = SettingsSnapshotMapper.KEY_OPEN_DIALPAD_ON_START
    const val KEY_AUDIO_CODECS = SettingsSnapshotMapper.KEY_AUDIO_CODECS
    const val KEY_SELECTED_LINE = SettingsSnapshotMapper.KEY_SELECTED_LINE
    const val KEY_HAS_EVER_SELECTED = SettingsSnapshotMapper.KEY_HAS_EVER_SELECTED
    const val KEY_LAST_MESSAGE_SENDER = SettingsSnapshotMapper.KEY_LAST_MESSAGE_SENDER
    const val KEY_AUTO_START_BOOT = SettingsSnapshotMapper.KEY_AUTO_START_BOOT
    const val KEY_GLYPH_ENABLED = SettingsSnapshotMapper.KEY_GLYPH_ENABLED
    const val KEY_RINGBACK_ENABLED = SettingsSnapshotMapper.KEY_RINGBACK_ENABLED
    const val KEY_RINGBACK_PATH = SettingsSnapshotMapper.KEY_RINGBACK_PATH
    const val KEY_RINGBACK_NAME = SettingsSnapshotMapper.KEY_RINGBACK_NAME
    const val KEY_EMBEDDED_TS_ENABLED = SettingsSnapshotMapper.KEY_EMBEDDED_TS_ENABLED
    const val KEY_EMBEDDED_TS_HOSTNAME = SettingsSnapshotMapper.KEY_EMBEDDED_TS_HOSTNAME
    const val KEY_EMBEDDED_TS_CONTROL_URL = SettingsSnapshotMapper.KEY_EMBEDDED_TS_CONTROL_URL
    const val KEY_PUSH_ENABLED = SettingsSnapshotMapper.KEY_PUSH_ENABLED
    const val KEY_PUSH_MODE = SettingsSnapshotMapper.KEY_PUSH_MODE
    const val KEY_PUSH_WAKE_CHOICE = SettingsSnapshotMapper.KEY_PUSH_WAKE_CHOICE
    const val KEY_PUSH_DISTRIBUTOR = SettingsSnapshotMapper.KEY_PUSH_DISTRIBUTOR
    const val KEY_PUSH_UNIFIED_ENDPOINT = SettingsSnapshotMapper.KEY_PUSH_UNIFIED_ENDPOINT
    const val KEY_PUSH_NTFY_SERVER_URL = SettingsSnapshotMapper.KEY_PUSH_NTFY_SERVER_URL
    const val KEY_PUSH_NTFY_TOPIC = SettingsSnapshotMapper.KEY_PUSH_NTFY_TOPIC
    const val KEY_PUSH_RFC8599 = SettingsSnapshotMapper.KEY_PUSH_RFC8599
    const val KEY_PUSH_WEBPUSH = SettingsSnapshotMapper.KEY_PUSH_WEBPUSH
    const val KEY_SMS_SAVED_SENDERS_ONLY = SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY
    const val KEY_SIP_ENGINE_CHOICE = SettingsSnapshotMapper.KEY_SIP_ENGINE_CHOICE
    const val KEY_EMERGENCY_NO_SIM_LINE = SettingsSnapshotMapper.KEY_EMERGENCY_NO_SIM_LINE
    const val KEY_EMERGENCY_LINE_FAIL_LINE = SettingsSnapshotMapper.KEY_EMERGENCY_LINE_FAIL_LINE
    const val KEY_EMERGENCY_ALLOW_UNENCRYPTED = SettingsSnapshotMapper.KEY_EMERGENCY_ALLOW_UNENCRYPTED
    const val KEY_EMERGENCY_ALLOW_PATH_SKIP = SettingsSnapshotMapper.KEY_EMERGENCY_ALLOW_PATH_SKIP
    const val KEY_CONTACTS_RECENTS_CONTACT_LIST = SettingsSnapshotMapper.KEY_CONTACTS_RECENTS_CONTACT_LIST
    const val KEY_CONTACTS_RECENTS_SORT_BY = SettingsSnapshotMapper.KEY_CONTACTS_RECENTS_SORT_BY
    const val KEY_CONTACTS_RECENTS_NAME_FORMAT = SettingsSnapshotMapper.KEY_CONTACTS_RECENTS_NAME_FORMAT
    const val KEY_CONTACTS_RECENTS_GROUP_REPEAT_CALLS = SettingsSnapshotMapper.KEY_CONTACTS_RECENTS_GROUP_REPEAT_CALLS

    fun encodeBoolean(value: Boolean): Boolean = value

    fun encodeString(value: String?): String? = value

    fun encodeListTapBehavior(behavior: ListTapBehavior): String = behavior.name

    fun encodeDialpadCallButtonMode(mode: DialpadCallButtonMode): String = mode.name

    fun encodeDialpadSkin(skin: DialpadSkin): String = skin.name

    fun encodeAudioCodecPreferences(preferences: List<AudioCodecPreference>): String? =
        AudioCodecInfo.serializePreferences(preferences)

    fun encodeSelectedLineKey(lineId: CallLineId?): String? = lineId?.storageKey

    fun encodeEmbeddedTailscaleHostname(hostname: String): String =
        hostname.trim().ifBlank { "evensteven" }

    fun encodeEmbeddedTailscaleControlUrl(controlUrl: String): String =
        controlUrl.trim()

    fun encodePushMode(mode: PushMode): String = mode.name

    fun encodePushWakeChoice(choice: PushWakeChoice): String = choice.name

    fun encodePushDistributorPackage(pkg: String): String = pkg.trim()

    fun encodePushUnifiedEndpoint(endpoint: String): String = endpoint.trim()

    fun encodePushNtfyServerUrl(serverUrl: String): String =
        PushConfigHelper.normalizeNtfyServerUrl(serverUrl).ifBlank { serverUrl.trim() }

    fun encodePushNtfyTopic(topic: String): String =
        PushConfigHelper.sanitizeNtfyTopic(topic)

    fun encodeSipEngineChoiceRaw(raw: String?): String? = raw

    /** Persisted inbound-alert preference: true = saved senders only, false (default) = all. */
    fun encodeSmsSavedSendersOnly(value: Boolean): Boolean = value

    fun encodeEmergencyLineKey(lineId: CallLineId?): String? = lineId?.storageKey

    fun encodeContactListStyle(style: ContactListStyle): String = style.name
    fun encodeContactSortBy(sortBy: ContactSortBy): String = sortBy.name
    fun encodeContactNameFormat(format: ContactNameFormat): String = format.name
    fun encodeGroupRepeatCalls(groupRepeatCalls: GroupRepeatCalls): String = groupRepeatCalls.name
}
