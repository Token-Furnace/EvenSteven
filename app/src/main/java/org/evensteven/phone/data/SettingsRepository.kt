package org.evensteven.phone.data

import android.content.Context
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.routing.RoutingPolicy
import org.evensteven.shell.settings.ShellPreferences
import java.util.UUID

@Immutable
data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val forceEmergencyViaSim: Boolean = true,
    val listTapBehavior: ListTapBehavior = ListTapBehavior.SMART_REMEMBER,
    val dialpadCallButtonMode: DialpadCallButtonMode = DialpadCallButtonMode.SELECTED_LINE,
    val dialpadSkin: DialpadSkin = DialpadSkin.MATERIAL_PILLS,
    val openDialpadOnStart: Boolean = false,
    val audioCodecPreferences: List<AudioCodecPreference> = emptyList(),
    val selectedLineId: CallLineId? = null,
    val hasEverSelectedLine: Boolean = false,
    val autoStartSipOnBoot: Boolean = true,
    val nothingGlyphEnabled: Boolean = true,
    val customRingbackEnabled: Boolean = false,
    val customRingbackPath: String? = null,
    val customRingbackName: String? = null,
    val embeddedTailscaleEnabled: Boolean = false,
    val embeddedTailscaleHostname: String = "evensteven",
    val embeddedTailscaleControlUrl: String = "",
    val pushEnabled: Boolean = false,
    val pushMode: PushMode = PushMode.UNIFIED_PUSH,
    val pushDistributorPackage: String = "",
    val pushUnifiedEndpoint: String = "",
    val pushNtfyServerUrl: String = "https://ntfy.sh",
    val pushNtfyTopic: String = "",
    val pushRfc8599Enabled: Boolean = false,
    val pushWebPushEncrypted: Boolean = false,
    // Raw stored SIP engine choice; null = absent. Preserved verbatim
    // (unknown values included) — never mapped to an enum/default here.
    val sipEngineChoiceRaw: String? = null
) {
    val routingPolicy: RoutingPolicy
        get() = RoutingPolicy(
            forceEmergencyViaSim = forceEmergencyViaSim,
            listTapBehavior = listTapBehavior
        )
}

class SettingsRepository(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val shellPreferences = ShellPreferences(context)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val current: AppSettings get() = _settings.value

    private fun load(): AppSettings = AppSettings(
        themeMode = shellPreferences.themeMode,
        dynamicColor = prefs.getBoolean(KEY_DYNAMIC_COLOR, true),
        forceEmergencyViaSim = prefs.getBoolean(KEY_FORCE_EMERGENCY_SIM, true),
        listTapBehavior = runCatching {
            ListTapBehavior.valueOf(
                prefs.getString(KEY_LIST_TAP_BEHAVIOR, ListTapBehavior.SMART_REMEMBER.name)
                    ?: ListTapBehavior.SMART_REMEMBER.name
            )
        }.getOrDefault(ListTapBehavior.SMART_REMEMBER),
        dialpadCallButtonMode = runCatching {
            DialpadCallButtonMode.valueOf(
                prefs.getString(KEY_DIALPAD_BUTTON_MODE, DialpadCallButtonMode.SELECTED_LINE.name)
                    ?: DialpadCallButtonMode.SELECTED_LINE.name
            )
        }.getOrDefault(DialpadCallButtonMode.SELECTED_LINE),
        dialpadSkin = runCatching {
            DialpadSkin.valueOf(
                prefs.getString(KEY_DIALPAD_SKIN, DialpadSkin.MATERIAL_PILLS.name)
                    ?: DialpadSkin.MATERIAL_PILLS.name
            )
        }.getOrDefault(DialpadSkin.MATERIAL_PILLS),
        openDialpadOnStart = prefs.getBoolean(KEY_OPEN_DIALPAD_ON_START, false),
        audioCodecPreferences = AudioCodecInfo.parsePreferences(prefs.getString(KEY_AUDIO_CODECS, null)),
        selectedLineId = CallLineId.fromStorageKey(prefs.getString(KEY_SELECTED_LINE, null)),
        hasEverSelectedLine = prefs.getBoolean(KEY_HAS_EVER_SELECTED, false),
        autoStartSipOnBoot = prefs.getBoolean(KEY_AUTO_START_BOOT, true),
        nothingGlyphEnabled = prefs.getBoolean(KEY_GLYPH_ENABLED, true),
        customRingbackEnabled = prefs.getBoolean(KEY_RINGBACK_ENABLED, false),
        customRingbackPath = prefs.getString(KEY_RINGBACK_PATH, null),
        customRingbackName = prefs.getString(KEY_RINGBACK_NAME, null),
        embeddedTailscaleEnabled = prefs.getBoolean(KEY_EMBEDDED_TS_ENABLED, false),
        embeddedTailscaleHostname = prefs.getString(KEY_EMBEDDED_TS_HOSTNAME, "evensteven").orEmpty().ifBlank { "evensteven" },
        embeddedTailscaleControlUrl = prefs.getString(KEY_EMBEDDED_TS_CONTROL_URL, "").orEmpty(),
        pushEnabled = prefs.getBoolean(KEY_PUSH_ENABLED, false),
        pushMode = runCatching {
            PushMode.valueOf(prefs.getString(KEY_PUSH_MODE, PushMode.UNIFIED_PUSH.name) ?: PushMode.UNIFIED_PUSH.name)
        }.getOrDefault(PushMode.UNIFIED_PUSH),
        pushDistributorPackage = prefs.getString(KEY_PUSH_DISTRIBUTOR, "").orEmpty(),
        pushUnifiedEndpoint = prefs.getString(KEY_PUSH_UNIFIED_ENDPOINT, "").orEmpty(),
        pushNtfyServerUrl = prefs.getString(KEY_PUSH_NTFY_SERVER_URL, "https://ntfy.sh").orEmpty().ifBlank { "https://ntfy.sh" },
        pushNtfyTopic = prefs.getString(KEY_PUSH_NTFY_TOPIC, "").orEmpty(),
        pushRfc8599Enabled = prefs.getBoolean(KEY_PUSH_RFC8599, false),
        pushWebPushEncrypted = prefs.getBoolean(KEY_PUSH_WEBPUSH, false),
        sipEngineChoiceRaw = prefs.getString(KEY_SIP_ENGINE_CHOICE, null)
    )

    fun setThemeMode(mode: ThemeMode) {
        shellPreferences.themeMode = mode
        _settings.value = _settings.value.copy(themeMode = mode)
    }

    fun setDynamicColor(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DYNAMIC_COLOR, enabled).apply()
        _settings.value = _settings.value.copy(dynamicColor = enabled)
    }

    fun setForceEmergencyViaSim(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FORCE_EMERGENCY_SIM, enabled).apply()
        _settings.value = _settings.value.copy(forceEmergencyViaSim = enabled)
    }

    fun setListTapBehavior(behavior: ListTapBehavior) {
        prefs.edit().putString(KEY_LIST_TAP_BEHAVIOR, behavior.name).apply()
        _settings.value = _settings.value.copy(listTapBehavior = behavior)
    }

    fun setDialpadCallButtonMode(mode: DialpadCallButtonMode) {
        prefs.edit().putString(KEY_DIALPAD_BUTTON_MODE, mode.name).apply()
        _settings.value = _settings.value.copy(dialpadCallButtonMode = mode)
    }

    fun setDialpadSkin(skin: DialpadSkin) {
        prefs.edit().putString(KEY_DIALPAD_SKIN, skin.name).apply()
        _settings.value = _settings.value.copy(dialpadSkin = skin)
    }

    fun setOpenDialpadOnStart(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OPEN_DIALPAD_ON_START, enabled).apply()
        _settings.value = _settings.value.copy(openDialpadOnStart = enabled)
    }

    fun setAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        val serialized = AudioCodecInfo.serializePreferences(preferences)
        prefs.edit().putString(KEY_AUDIO_CODECS, serialized).apply()
        _settings.value = _settings.value.copy(audioCodecPreferences = preferences)
    }

    fun setSelectedLine(lineId: CallLineId?, markAsUserChosen: Boolean = true) {
        val nextHasEver = if (markAsUserChosen && lineId != null) true else _settings.value.hasEverSelectedLine
        prefs.edit()
            .putString(KEY_SELECTED_LINE, lineId?.storageKey)
            .putBoolean(KEY_HAS_EVER_SELECTED, nextHasEver)
            .apply()
        _settings.value = _settings.value.copy(
            selectedLineId = lineId,
            hasEverSelectedLine = nextHasEver
        )
    }

    fun setAutoStartSipOnBoot(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START_BOOT, enabled).apply()
        _settings.value = _settings.value.copy(autoStartSipOnBoot = enabled)
    }

    fun isAutoStartSipOnBoot(): Boolean = _settings.value.autoStartSipOnBoot

    fun setNothingGlyphEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GLYPH_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(nothingGlyphEnabled = enabled)
    }

    fun isNothingGlyphEnabled(): Boolean = _settings.value.nothingGlyphEnabled

    fun setCustomRingbackEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RINGBACK_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(customRingbackEnabled = enabled)
    }

    fun setCustomRingbackFile(path: String?, name: String?, enabled: Boolean) {
        prefs.edit()
            .putString(KEY_RINGBACK_PATH, path)
            .putString(KEY_RINGBACK_NAME, name)
            .putBoolean(KEY_RINGBACK_ENABLED, enabled)
            .apply()
        _settings.value = _settings.value.copy(
            customRingbackPath = path,
            customRingbackName = name,
            customRingbackEnabled = enabled
        )
    }

    fun setEmbeddedTailscaleEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_EMBEDDED_TS_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(embeddedTailscaleEnabled = enabled)
    }

    fun setEmbeddedTailscaleConfig(hostname: String, controlUrl: String) {
        val cleanHost = hostname.trim().ifBlank { "evensteven" }
        val cleanControl = controlUrl.trim()
        prefs.edit()
            .putString(KEY_EMBEDDED_TS_HOSTNAME, cleanHost)
            .putString(KEY_EMBEDDED_TS_CONTROL_URL, cleanControl)
            .apply()
        _settings.value = _settings.value.copy(
            embeddedTailscaleHostname = cleanHost,
            embeddedTailscaleControlUrl = cleanControl
        )
    }

    fun setPushEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PUSH_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(pushEnabled = enabled)
    }

    fun setPushMode(mode: PushMode) {
        prefs.edit().putString(KEY_PUSH_MODE, mode.name).apply()
        _settings.value = _settings.value.copy(pushMode = mode)
    }

    fun setPushDistributorPackage(pkg: String) {
        val clean = pkg.trim()
        prefs.edit().putString(KEY_PUSH_DISTRIBUTOR, clean).apply()
        _settings.value = _settings.value.copy(pushDistributorPackage = clean)
    }

    fun setPushUnifiedEndpoint(endpoint: String) {
        val clean = endpoint.trim()
        prefs.edit().putString(KEY_PUSH_UNIFIED_ENDPOINT, clean).apply()
        _settings.value = _settings.value.copy(pushUnifiedEndpoint = clean)
    }

    fun setPushNtfyConfig(serverUrl: String, topic: String) {
        val cleanServer = PushConfigHelper.normalizeNtfyServerUrl(serverUrl).ifBlank { serverUrl.trim() }
        val cleanTopic = PushConfigHelper.sanitizeNtfyTopic(topic)
        prefs.edit()
            .putString(KEY_PUSH_NTFY_SERVER_URL, cleanServer)
            .putString(KEY_PUSH_NTFY_TOPIC, cleanTopic)
            .apply()
        _settings.value = _settings.value.copy(
            pushNtfyServerUrl = cleanServer,
            pushNtfyTopic = cleanTopic
        )
    }

    fun setPushNtfyTopic(topic: String) {
        val cleanTopic = PushConfigHelper.sanitizeNtfyTopic(topic)
        prefs.edit().putString(KEY_PUSH_NTFY_TOPIC, cleanTopic).apply()
        _settings.value = _settings.value.copy(pushNtfyTopic = cleanTopic)
    }

    fun setPushRfc8599Enabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PUSH_RFC8599, enabled).apply()
        _settings.value = _settings.value.copy(pushRfc8599Enabled = enabled)
    }

    fun setPushWebPushEncrypted(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PUSH_WEBPUSH, enabled).apply()
        _settings.value = _settings.value.copy(pushWebPushEncrypted = enabled)
    }

    /** Stores the raw value verbatim; unknown strings are preserved, never mapped to a default. Null removes the key (absent). */
    fun setSipEngineChoiceRaw(raw: String?) {
        prefs.edit().putString(KEY_SIP_ENGINE_CHOICE, raw).apply()
        _settings.value = _settings.value.copy(sipEngineChoiceRaw = raw)
    }

    fun getOrCreatePushToken(): String {
        val existing = prefs.getString(KEY_PUSH_UP_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_PUSH_UP_TOKEN, created).apply()
        return created
    }

    companion object {
        private const val PREFS_NAME = "evensteven_settings"
        private const val KEY_DYNAMIC_COLOR = "dynamic_color"
        private const val KEY_FORCE_EMERGENCY_SIM = "force_emergency_via_sim"
        private const val KEY_LIST_TAP_BEHAVIOR = "list_tap_behavior"
        private const val KEY_DIALPAD_BUTTON_MODE = "dialpad_call_button_mode"
        private const val KEY_DIALPAD_SKIN = "dialpad_skin"
        private const val KEY_OPEN_DIALPAD_ON_START = "open_dialpad_on_start"
        private const val KEY_AUDIO_CODECS = "sip_audio_codecs"
        private const val KEY_SELECTED_LINE = "selected_line_key"
        private const val KEY_HAS_EVER_SELECTED = "has_ever_selected_line"
        private const val KEY_AUTO_START_BOOT = "auto_start_sip_boot"
        private const val KEY_GLYPH_ENABLED = "nothing_glyph_enabled"
        private const val KEY_RINGBACK_ENABLED = "custom_ringback_enabled"
        private const val KEY_RINGBACK_PATH = "custom_ringback_path"
        private const val KEY_RINGBACK_NAME = "custom_ringback_name"
        private const val KEY_EMBEDDED_TS_ENABLED = "embedded_ts_enabled"
        private const val KEY_EMBEDDED_TS_HOSTNAME = "embedded_ts_hostname"
        private const val KEY_EMBEDDED_TS_CONTROL_URL = "embedded_ts_control_url"
        private const val KEY_PUSH_ENABLED = "push_enabled"
        private const val KEY_PUSH_MODE = "push_mode"
        private const val KEY_PUSH_DISTRIBUTOR = "push_distributor_pkg"
        private const val KEY_PUSH_UNIFIED_ENDPOINT = "push_unified_endpoint"
        private const val KEY_PUSH_NTFY_SERVER_URL = "push_ntfy_server_url"
        private const val KEY_PUSH_NTFY_TOPIC = "push_ntfy_topic"
        private const val KEY_PUSH_RFC8599 = "push_rfc8599_enabled"
        private const val KEY_PUSH_WEBPUSH = "push_webpush_encrypted"
        private const val KEY_SIP_ENGINE_CHOICE = "sip_engine_choice"
        private const val KEY_PUSH_UP_TOKEN = "push_up_token"
    }
}
