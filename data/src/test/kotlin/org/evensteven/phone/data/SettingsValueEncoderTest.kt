package org.evensteven.phone.data

import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.ContactListStyle
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsValueEncoderTest {

    @Test
    fun storageKeysRemainByteIdentical() {
        assertEquals("dynamic_color", SettingsValueEncoder.KEY_DYNAMIC_COLOR)
        assertEquals("force_emergency_via_sim", SettingsValueEncoder.KEY_FORCE_EMERGENCY_SIM)
        assertEquals("list_tap_behavior", SettingsValueEncoder.KEY_LIST_TAP_BEHAVIOR)
        assertEquals("contact_list_style", SettingsValueEncoder.KEY_CONTACT_LIST_STYLE)
        assertEquals("dialpad_call_button_mode", SettingsValueEncoder.KEY_DIALPAD_BUTTON_MODE)
        assertEquals("dialpad_skin", SettingsValueEncoder.KEY_DIALPAD_SKIN)
        assertEquals("open_dialpad_on_start", SettingsValueEncoder.KEY_OPEN_DIALPAD_ON_START)
        assertEquals("sip_audio_codecs", SettingsValueEncoder.KEY_AUDIO_CODECS)
        assertEquals("selected_line_key", SettingsValueEncoder.KEY_SELECTED_LINE)
        assertEquals("has_ever_selected_line", SettingsValueEncoder.KEY_HAS_EVER_SELECTED)
        assertEquals("auto_start_sip_boot", SettingsValueEncoder.KEY_AUTO_START_BOOT)
        assertEquals("nothing_glyph_enabled", SettingsValueEncoder.KEY_GLYPH_ENABLED)
        assertEquals("custom_ringback_enabled", SettingsValueEncoder.KEY_RINGBACK_ENABLED)
        assertEquals("custom_ringback_path", SettingsValueEncoder.KEY_RINGBACK_PATH)
        assertEquals("custom_ringback_name", SettingsValueEncoder.KEY_RINGBACK_NAME)
        assertEquals("embedded_ts_enabled", SettingsValueEncoder.KEY_EMBEDDED_TS_ENABLED)
        assertEquals("embedded_ts_hostname", SettingsValueEncoder.KEY_EMBEDDED_TS_HOSTNAME)
        assertEquals("embedded_ts_control_url", SettingsValueEncoder.KEY_EMBEDDED_TS_CONTROL_URL)
        assertEquals("push_enabled", SettingsValueEncoder.KEY_PUSH_ENABLED)
        assertEquals("push_mode", SettingsValueEncoder.KEY_PUSH_MODE)
        assertEquals("push_distributor_pkg", SettingsValueEncoder.KEY_PUSH_DISTRIBUTOR)
        assertEquals("push_unified_endpoint", SettingsValueEncoder.KEY_PUSH_UNIFIED_ENDPOINT)
        assertEquals("push_ntfy_server_url", SettingsValueEncoder.KEY_PUSH_NTFY_SERVER_URL)
        assertEquals("push_ntfy_topic", SettingsValueEncoder.KEY_PUSH_NTFY_TOPIC)
        assertEquals("push_rfc8599_enabled", SettingsValueEncoder.KEY_PUSH_RFC8599)
        assertEquals("push_webpush_encrypted", SettingsValueEncoder.KEY_PUSH_WEBPUSH)
        assertEquals("sip_engine_choice", SettingsValueEncoder.KEY_SIP_ENGINE_CHOICE)
        assertEquals("sms_saved_senders_only", SettingsValueEncoder.KEY_SMS_SAVED_SENDERS_ONLY)
    }

    @Test
    fun enumsEncodeAsExactStorageStrings() {
        assertEquals(
            "SMART_REMEMBER",
            SettingsValueEncoder.encodeListTapBehavior(ListTapBehavior.SMART_REMEMBER)
        )
        assertEquals(
            "SELECTED_LINE",
            SettingsValueEncoder.encodeDialpadCallButtonMode(DialpadCallButtonMode.SELECTED_LINE)
        )
        assertEquals(
            "MATERIAL_PILLS",
            SettingsValueEncoder.encodeDialpadSkin(DialpadSkin.MATERIAL_PILLS)
        )
        assertEquals(
            "UNIFIED_PUSH",
            SettingsValueEncoder.encodePushMode(PushMode.UNIFIED_PUSH)
        )
    }

    @Test
    fun contactListStyle_storageKeysRoundTripBothValues() {
        assertEquals(
            "grouped_by_person",
            SettingsValueEncoder.encodeContactListStyle(ContactListStyle.GROUPED_BY_PERSON)
        )
        assertEquals(
            "one_per_number",
            SettingsValueEncoder.encodeContactListStyle(ContactListStyle.ONE_PER_NUMBER)
        )
        ContactListStyle.entries.forEach { style ->
            assertEquals(style, ContactListStyle.fromStorageKey(SettingsValueEncoder.encodeContactListStyle(style)))
        }
    }

    @Test
    fun enumStorageStringsRoundTripAndUnknownNamesFallBackAsToday() {
        val listTapEncoded =
            SettingsValueEncoder.encodeListTapBehavior(ListTapBehavior.SMART_REMEMBER)
        assertEquals(
            ListTapBehavior.valueOf(listTapEncoded),
            ListTapBehavior.SMART_REMEMBER
        )
        assertEquals(
            ListTapBehavior.SMART_REMEMBER,
            runCatching { ListTapBehavior.valueOf("UNKNOWN_FUTURE_TAP_BEHAVIOR") }
                .getOrDefault(ListTapBehavior.SMART_REMEMBER)
        )

        val buttonModeEncoded =
            SettingsValueEncoder.encodeDialpadCallButtonMode(DialpadCallButtonMode.SELECTED_LINE)
        assertEquals(
            DialpadCallButtonMode.valueOf(buttonModeEncoded),
            DialpadCallButtonMode.SELECTED_LINE
        )
        assertEquals(
            DialpadCallButtonMode.SELECTED_LINE,
            runCatching { DialpadCallButtonMode.valueOf("UNKNOWN_FUTURE_BUTTON_MODE") }
                .getOrDefault(DialpadCallButtonMode.SELECTED_LINE)
        )

        val skinEncoded = SettingsValueEncoder.encodeDialpadSkin(DialpadSkin.MATERIAL_PILLS)
        assertEquals(DialpadSkin.valueOf(skinEncoded), DialpadSkin.MATERIAL_PILLS)
        assertEquals(
            DialpadSkin.MATERIAL_PILLS,
            runCatching { DialpadSkin.valueOf("UNKNOWN_FUTURE_SKIN") }
                .getOrDefault(DialpadSkin.MATERIAL_PILLS)
        )

        val pushModeEncoded = SettingsValueEncoder.encodePushMode(PushMode.UNIFIED_PUSH)
        assertEquals(PushMode.valueOf(pushModeEncoded), PushMode.UNIFIED_PUSH)
        assertEquals(
            PushMode.UNIFIED_PUSH,
            runCatching { PushMode.valueOf("UNKNOWN_FUTURE_PUSH_MODE") }
                .getOrDefault(PushMode.UNIFIED_PUSH)
        )
    }

    @Test
    fun booleansAndStringsAreWrittenVerbatim() {
        assertEquals(true, SettingsValueEncoder.encodeBoolean(true))
        assertEquals(false, SettingsValueEncoder.encodeBoolean(false))
        assertEquals("", SettingsValueEncoder.encodeString(""))
        assertEquals("ringback.ogg", SettingsValueEncoder.encodeString("ringback.ogg"))
        assertNull(SettingsValueEncoder.encodeString(null))
        assertNull(SettingsValueEncoder.encodeSelectedLineKey(null))
    }

    @Test
    fun smsSavedSendersOnlyEncodesVerbatim() {
        assertEquals(true, SettingsValueEncoder.encodeSmsSavedSendersOnly(true))
        assertEquals(false, SettingsValueEncoder.encodeSmsSavedSendersOnly(false))
    }

    @Test
    fun audioCodecPreferencesUseExistingSerializer() {
        val preferences = emptyList<AudioCodecPreference>()
        val encoded = SettingsValueEncoder.encodeAudioCodecPreferences(preferences)
        assertEquals(AudioCodecInfo.serializePreferences(preferences), encoded)
        assertEquals(preferences, AudioCodecInfo.parsePreferences(encoded))
    }

    @Test
    fun embeddedTailscaleValuesKeepExistingNormalization() {
        assertEquals(
            "evensteven",
            SettingsValueEncoder.encodeEmbeddedTailscaleHostname("")
        )
        assertEquals(
            "evensteven",
            SettingsValueEncoder.encodeEmbeddedTailscaleHostname("   ")
        )
        assertEquals(
            "phone",
            SettingsValueEncoder.encodeEmbeddedTailscaleHostname("  phone  ")
        )
        assertEquals(
            "https://control.example",
            SettingsValueEncoder.encodeEmbeddedTailscaleControlUrl("  https://control.example  ")
        )
        assertEquals(
            "",
            SettingsValueEncoder.encodeEmbeddedTailscaleControlUrl("   ")
        )
    }

    @Test
    fun pushStringsKeepExistingTrimAndNormalization() {
        assertEquals(
            "com.example.distributor",
            SettingsValueEncoder.encodePushDistributorPackage("  com.example.distributor  ")
        )
        assertEquals(
            "https://push.example/api",
            SettingsValueEncoder.encodePushUnifiedEndpoint("  https://push.example/api  ")
        )

        val rawServer = "  https://ntfy.example  "
        assertEquals(
            PushConfigHelper.normalizeNtfyServerUrl(rawServer).ifBlank { rawServer.trim() },
            SettingsValueEncoder.encodePushNtfyServerUrl(rawServer)
        )
        val rawTopic = "  evensteven-topic  "
        assertEquals(
            PushConfigHelper.sanitizeNtfyTopic(rawTopic),
            SettingsValueEncoder.encodePushNtfyTopic(rawTopic)
        )
    }

    @Test
    fun sipEngineChoiceRawIsPreservedVerbatim() {
        assertNull(SettingsValueEncoder.encodeSipEngineChoiceRaw(null))
        assertEquals("", SettingsValueEncoder.encodeSipEngineChoiceRaw(""))
        assertEquals("   ", SettingsValueEncoder.encodeSipEngineChoiceRaw("   "))
        assertEquals(
            "UNKNOWN_ENGINE_FROM_THE_FUTURE",
            SettingsValueEncoder.encodeSipEngineChoiceRaw("UNKNOWN_ENGINE_FROM_THE_FUTURE")
        )
        assertEquals(
            "  MixedCase Engine  ",
            SettingsValueEncoder.encodeSipEngineChoiceRaw("  MixedCase Engine  ")
        )
    }
}
