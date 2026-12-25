package org.evensteven.phone.data

import android.content.Context
import org.evensteven.phone.data.backup.PrefsCheckpoint
import org.evensteven.phone.data.backup.putAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CaptionSpeedRecord
import org.evensteven.phone.model.CaptionsEngine
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice
import org.evensteven.phone.routing.RoutingPolicy
import org.evensteven.phone.screening.EmergencyCallbackWindow
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.SmsScreeningConfig
import org.evensteven.shell.settings.ShellPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private const val TEXTS_PREFS_LOG_TAG = "EvenStevenSettings"
private const val KEY_TEXTS_ALL_DEFAULT = "sms_texts_all_default"
private fun KEY_TEXTS_CHOICE(listId: String): String = "sms_texts_choice_$listId"
private fun KEY_TEXTS_SIM(subId: Int, listId: String): String = "sms_texts_sim_${subId}_${listId}"
/** Board-aligned Texts key prefixes (ES-SMS23): a list id follows "sms_texts_choice_", a SIM subscription id "sms_texts_sim_<sub>_". */
private const val TEXTS_CHOICE_PREFIX = "sms_texts_choice_"
private const val SIM_PREFIX = "sms_texts_sim_"
private const val TEXTS_ALL_DEFAULT_KEY = "sms_texts_all_default"

/** Every Texts-storage key (ES-SMS23): the per-list cells, the per-SIM overrides, the all-line default. */
private fun isTextsKey(key: String): Boolean =
    key.startsWith(TEXTS_CHOICE_PREFIX) || key.startsWith(SIM_PREFIX) || key == TEXTS_ALL_DEFAULT_KEY

/** Category-only Texts-prefs malformed read log; a logging failure never escapes the read. */
private fun logTextsPrefsMalformed(category: String) {
    try { android.util.Log.w(TEXTS_PREFS_LOG_TAG, "TEXTS_PREFS $category") } catch (_: Throwable) { }
}

/** ONE shared Texts chain: SIM-per-list override > per-list > all-line default. A key that exists but holds a wrong type, unknown value or null is malformed -> explicit OFF fail-closed and stops the chain; an absent key falls through. Never throws on wrong-type stored values. */
private fun textsChoiceChain(values: Map<String, Any?>, subId: Int?, listId: String?, allowSim: Boolean): TextsChoice? =
    runCatching {
        val simOk = allowSim && subId != null && subId >= 0 && subId != Int.MAX_VALUE
        if (simOk && !listId.isNullOrEmpty()) {
            val simKey = KEY_TEXTS_SIM(subId, listId)
            if (values.containsKey(simKey)) {
                values[simKey]?.let { parseTextsValue(it) }?.let { return@runCatching it }
                return@runCatching TextsChoice.OFF
            }
        }
        if (!listId.isNullOrEmpty()) {
            val perKey = KEY_TEXTS_CHOICE(listId)
            if (values.containsKey(perKey)) {
                values[perKey]?.let { parseTextsValue(it) }?.let { return@runCatching it }
                return@runCatching TextsChoice.OFF
            }
        }
        if (values.containsKey(KEY_TEXTS_ALL_DEFAULT)) {
            values[KEY_TEXTS_ALL_DEFAULT]?.let { parseTextsValue(it) }?.let { return@runCatching it }
            return@runCatching TextsChoice.OFF
        }
        TextsChoice.OFF
    }.onFailure { logTextsPrefsMalformed("category=chain_failed") }.getOrDefault(TextsChoice.OFF)

/** String enum value: valid name -> choice; wrong type, unknown value or null -> null = malformed. */
private fun parseTextsValue(raw: Any?): TextsChoice? =
    if (raw is String) TextsChoice.entries.firstOrNull { it.name == raw } else null

/**
 * ES-SMS23 interruption safety seam: invoked between the staged remapped Texts choices and their
 * single atomic prefs commit. Tests inject a kill (throw) or observe the staged window here; in
 * production it is always null and nothing runs.
 */
internal var textsRemapBeforeCommit: (() -> Unit)? = null



    val AppSettings.routingPolicy: RoutingPolicy
        get() = RoutingPolicy(
            forceEmergencyViaSim = forceEmergencyViaSim,
            listTapBehavior = listTapBehavior,
            emergencyNoSimLine = emergencyNoSimLine
        )

    val AppSettings.screeningConfig: ScreeningConfig
        get() = ScreeningConfig(
            enabled = screeningEnabled,
            actions = screeningActions,
            foreignPrefixes = screeningForeignPrefixes,
            explicitDeny = screeningExplicitDeny,
            explicitAllow = screeningExplicitAllow,
            allowedCountries = screeningAllowedCountries,
            scamCodeExceptions = screeningScamCodeExceptions,
        )

    val AppSettings.smsScreeningConfig: SmsScreeningConfig
        get() = SmsScreeningConfig(
            enabled = smsScreeningEnabled,
            rejectUnknown = smsScreeningRejectUnknown,
            rejectWithheld = smsScreeningRejectWithheld,
            foreignPrefixes = smsScreeningForeignPrefixes,
            explicitDeny = smsScreeningExplicitDeny,
            explicitAllow = smsScreeningExplicitAllow,
            keywordRules = smsScreeningKeywordRules,
        )

/** Per-list Texts-channel choice for incoming SMS: OFF, WARN or MOVE_TO_BLOCKED. */
enum class TextsChoice { OFF, WARN, MOVE_TO_BLOCKED }

class SettingsRepository(context: Context) {

    private val appContext = context.applicationContext

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val smsPrefs = appContext.getSharedPreferences(SMS_PREFS_NAME, Context.MODE_PRIVATE)

    private val shellPreferences = ShellPreferences(context)

    init {
        org.evensteven.phone.sms.TextsWarnBannerStore.loadVersion(appContext)
    }

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _textsSignal = MutableStateFlow(0)

    val current: AppSettings get() = _settings.value

    private fun load(): AppSettings {
        val base = SettingsSnapshotMapper.map(
            values = prefs.all,
            themeMode = shellPreferences.themeMode,
            captionsDefault = CaptionsBuildDefaults.enabled
        )
        // #36 screening policy decodes from the same prefs map via its codec
        // (rebased onto the #211 mapper load; AppSettings defaults stay fail-open).
        val screening = ScreeningConfigCodec.decode(prefs.all)
        // #448 SMS screening policy decodes from its own prefs file via its
        // codec; AppSettings defaults stay fail-open until a writer lands.
        val sms = SmsScreeningConfigCodec.decode(smsPrefs.all.filterValues { it != null })
        return base.copy(
            screeningEnabled = screening.enabled,
            screeningActions = screening.actions,
            screeningForeignPrefixes = screening.foreignPrefixes,
            screeningExplicitDeny = screening.explicitDeny,
            screeningExplicitAllow = screening.explicitAllow,
            screeningAllowedCountries = screening.allowedCountries,
            screeningScamCodeExceptions = screening.scamCodeExceptions,
            smsScreeningEnabled = sms.enabled,
            smsScreeningRejectUnknown = sms.rejectUnknown,
            smsScreeningRejectWithheld = sms.rejectWithheld,
            smsScreeningForeignPrefixes = sms.foreignPrefixes,
            smsScreeningExplicitDeny = sms.explicitDeny,
            smsScreeningExplicitAllow = sms.explicitAllow,
            smsScreeningKeywordRules = sms.keywordRules,
        )
    }

    fun setThemeMode(mode: ThemeMode) {
        shellPreferences.themeMode = mode
        _settings.value = _settings.value.copy(themeMode = mode)
    }

    fun setDynamicColor(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DYNAMIC_COLOR, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(dynamicColor = enabled)
    }

    fun setForceEmergencyViaSim(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FORCE_EMERGENCY_SIM, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(forceEmergencyViaSim = enabled)
    }

    fun setEmergencyNoSimLine(lineId: CallLineId?) {
        prefs.edit().putString(KEY_EMERGENCY_NO_SIM_LINE, SettingsValueEncoder.encodeEmergencyLineKey(lineId)).apply()
        _settings.value = _settings.value.copy(emergencyNoSimLine = lineId)
    }

    fun setEmergencyLineFailLine(lineId: CallLineId?) {
        prefs.edit().putString(KEY_EMERGENCY_LINE_FAIL_LINE, SettingsValueEncoder.encodeEmergencyLineKey(lineId)).apply()
        _settings.value = _settings.value.copy(emergencyLineFailLine = lineId)
    }

    fun setEmergencyAllowUnencrypted(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_EMERGENCY_ALLOW_UNENCRYPTED, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(emergencyAllowUnencrypted = enabled)
    }

    fun setEmergencyAllowPathSkip(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_EMERGENCY_ALLOW_PATH_SKIP, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(emergencyAllowPathSkip = enabled)
    }

    fun setListTapBehavior(behavior: ListTapBehavior) {
        prefs.edit().putString(KEY_LIST_TAP_BEHAVIOR, SettingsValueEncoder.encodeListTapBehavior(behavior)).apply()
        _settings.value = _settings.value.copy(listTapBehavior = behavior)
    }

    fun setDialpadCallButtonMode(mode: DialpadCallButtonMode) {
        prefs.edit().putString(KEY_DIALPAD_BUTTON_MODE, SettingsValueEncoder.encodeDialpadCallButtonMode(mode)).apply()
        _settings.value = _settings.value.copy(dialpadCallButtonMode = mode)
    }

    fun setDialpadSkin(skin: DialpadSkin) {
        prefs.edit().putString(KEY_DIALPAD_SKIN, SettingsValueEncoder.encodeDialpadSkin(skin)).apply()
        _settings.value = _settings.value.copy(dialpadSkin = skin)
    }

    fun setOpenDialpadOnStart(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OPEN_DIALPAD_ON_START, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(openDialpadOnStart = enabled)
    }

    fun setAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        val serialized = SettingsValueEncoder.encodeAudioCodecPreferences(preferences)
        prefs.edit().putString(KEY_AUDIO_CODECS, serialized).apply()
        _settings.value = _settings.value.copy(audioCodecPreferences = preferences)
    }

    fun setSelectedLine(lineId: CallLineId?, markAsUserChosen: Boolean = true) {
        val nextHasEver = if (markAsUserChosen && lineId != null) true else _settings.value.hasEverSelectedLine
        prefs.edit()
            .putString(KEY_SELECTED_LINE, SettingsValueEncoder.encodeSelectedLineKey(lineId))
            .putBoolean(KEY_HAS_EVER_SELECTED, SettingsValueEncoder.encodeBoolean(nextHasEver))
            .apply()
        _settings.value = _settings.value.copy(
            selectedLineId = lineId,
            hasEverSelectedLine = nextHasEver
        )
    }

    /** Remembers that the battery-exemption ask-once prompt was answered (Task B). */
    fun setBatteryExemptionAsked() {
        prefs.edit().putBoolean(KEY_BATTERY_EXEMPTION_ASKED, SettingsValueEncoder.encodeBoolean(true)).apply()
        _settings.value = _settings.value.copy(batteryExemptionAsked = true)
    }

    /** Remembers the new-message composer's sender across restarts (#820). */
    fun setLastMessageSender(senderId: String) {
        prefs.edit().putString(KEY_LAST_MESSAGE_SENDER, SettingsValueEncoder.encodeString(senderId)).apply()
        _settings.value = _settings.value.copy(lastMessageSenderId = senderId)
    }

    fun setAutoStartSipOnBoot(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START_BOOT, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(autoStartSipOnBoot = enabled)
    }

    fun isAutoStartSipOnBoot(): Boolean = _settings.value.autoStartSipOnBoot

    fun setNothingGlyphEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GLYPH_ENABLED, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(nothingGlyphEnabled = enabled)
    }

    fun isNothingGlyphEnabled(): Boolean = _settings.value.nothingGlyphEnabled

    fun setCustomRingbackEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RINGBACK_ENABLED, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(customRingbackEnabled = enabled)
    }

    fun setCustomRingbackFile(path: String?, name: String?, enabled: Boolean) {
        prefs.edit()
            .putString(KEY_RINGBACK_PATH, SettingsValueEncoder.encodeString(path))
            .putString(KEY_RINGBACK_NAME, SettingsValueEncoder.encodeString(name))
            .putBoolean(KEY_RINGBACK_ENABLED, SettingsValueEncoder.encodeBoolean(enabled))
            .apply()
        _settings.value = _settings.value.copy(
            customRingbackPath = path,
            customRingbackName = name,
            customRingbackEnabled = enabled
        )
    }

    fun setEmbeddedTailscaleEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_EMBEDDED_TS_ENABLED, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(embeddedTailscaleEnabled = enabled)
    }

    /**
     * Issue #783 follow-up: a backup restore brought back a Tailscale node sign-in.
     * Until the node next reaches RUNNING (or the user signs in/out), a NEEDS_LOGIN
     * means that saved sign-in is no longer valid and the UI must say so. Device-only:
     * never exported, kept across restores (see [DEVICE_ONLY_KEYS]).
     */
    var embeddedTsRestoredSignInPending: Boolean
        get() = prefs.getBoolean(KEY_EMBEDDED_TS_RESTORED_SIGNIN_PENDING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_EMBEDDED_TS_RESTORED_SIGNIN_PENDING, value).commit()
        }

    fun setEmbeddedTailscaleConfig(hostname: String, controlUrl: String) {
        val cleanHost = SettingsValueEncoder.encodeEmbeddedTailscaleHostname(hostname)
        val cleanControl = SettingsValueEncoder.encodeEmbeddedTailscaleControlUrl(controlUrl)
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
        val current = _settings.value
        val choice = when {
            !enabled -> PushWakeChoice.ALWAYS_ON
            current.pushWakeChoice == PushWakeChoice.ALWAYS_ON -> PushWakeChoice.fromLegacy(true, current.pushMode)
            else -> current.pushWakeChoice
        }
        val mirroredMode = when (choice) {
            PushWakeChoice.NTFY -> PushMode.DIRECT_NTFY
            PushWakeChoice.UNIFIED_PUSH -> PushMode.UNIFIED_PUSH
            PushWakeChoice.GOOGLE, PushWakeChoice.ALWAYS_ON -> current.pushMode
        }
        val mirroredEnabled = choice != PushWakeChoice.ALWAYS_ON
        prefs.edit()
            .putBoolean(KEY_PUSH_ENABLED, SettingsValueEncoder.encodeBoolean(mirroredEnabled))
            .putString(KEY_PUSH_MODE, SettingsValueEncoder.encodePushMode(mirroredMode))
            .putString(KEY_PUSH_WAKE_CHOICE, SettingsValueEncoder.encodePushWakeChoice(choice))
            .apply()
        _settings.value = current.copy(
            pushEnabled = mirroredEnabled,
            pushMode = mirroredMode,
            pushWakeChoice = choice
        )
    }

    fun setPushMode(mode: PushMode) {
        val current = _settings.value
        val choice = PushWakeChoice.fromLegacy(current.pushEnabled, mode)
        prefs.edit()
            .putString(KEY_PUSH_MODE, SettingsValueEncoder.encodePushMode(mode))
            .putString(KEY_PUSH_WAKE_CHOICE, SettingsValueEncoder.encodePushWakeChoice(choice))
            .apply()
        _settings.value = current.copy(
            pushMode = mode,
            pushWakeChoice = choice
        )
    }

    fun setPushWakeChoice(choice: PushWakeChoice) {
        val current = _settings.value
        val mirroredEnabled = choice != PushWakeChoice.ALWAYS_ON
        val mirroredMode = when (choice) {
            PushWakeChoice.UNIFIED_PUSH -> PushMode.UNIFIED_PUSH
            PushWakeChoice.NTFY -> PushMode.DIRECT_NTFY
            PushWakeChoice.ALWAYS_ON, PushWakeChoice.GOOGLE -> current.pushMode
        }
        prefs.edit()
            .putString(KEY_PUSH_WAKE_CHOICE, SettingsValueEncoder.encodePushWakeChoice(choice))
            .putBoolean(KEY_PUSH_ENABLED, SettingsValueEncoder.encodeBoolean(mirroredEnabled))
            .putString(KEY_PUSH_MODE, SettingsValueEncoder.encodePushMode(mirroredMode))
            .apply()
        _settings.value = current.copy(
            pushWakeChoice = choice,
            pushEnabled = mirroredEnabled,
            pushMode = mirroredMode
        )
    }

    fun setPushDistributorPackage(pkg: String) {
        val clean = SettingsValueEncoder.encodePushDistributorPackage(pkg)
        prefs.edit().putString(KEY_PUSH_DISTRIBUTOR, clean).apply()
        _settings.value = _settings.value.copy(pushDistributorPackage = clean)
    }

    fun setPushUnifiedEndpoint(endpoint: String) {
        val clean = SettingsValueEncoder.encodePushUnifiedEndpoint(endpoint)
        val pkg = _settings.value.pushDistributorPackage
        val editor = prefs.edit()
        editor.putString(KEY_PUSH_UNIFIED_ENDPOINT, clean) // legacy mirror for current distributor
        if (pkg.isNotBlank()) editor.putString("push_unified_endpoint:$pkg", clean)
        editor.apply()
        _settings.value = _settings.value.copy(pushUnifiedEndpoint = clean)
    }

    fun setPushUnifiedEndpoint(distributorPackage: String, endpoint: String) {
        val clean = SettingsValueEncoder.encodePushUnifiedEndpoint(endpoint)
        val editor = prefs.edit()
        editor.putString("push_unified_endpoint:$distributorPackage", clean)
        if (distributorPackage.isNotBlank() &&
            distributorPackage == _settings.value.pushDistributorPackage
        ) {
            // Current distributor: keep the legacy mirror and the live snapshot
            // in sync so leaving/retiring cannot resurrect a stale endpoint.
            editor.putString(KEY_PUSH_UNIFIED_ENDPOINT, clean)
            _settings.value = _settings.value.copy(pushUnifiedEndpoint = clean)
        }
        editor.apply()
    }

    fun getPushUnifiedEndpoint(distributorPackage: String): String {
        val perPkg = prefs.getString("push_unified_endpoint:$distributorPackage", null)
        if (!perPkg.isNullOrBlank()) return perPkg
        // Legacy fallback only for the current distributor's slot.
        return if (distributorPackage.isNotBlank() &&
            distributorPackage == _settings.value.pushDistributorPackage
        ) prefs.getString(KEY_PUSH_UNIFIED_ENDPOINT, null).orEmpty() else ""
    }

    fun removePushToken(distributorPackage: String) {
        prefs.edit().remove("push_up_token:$distributorPackage").apply()
    }

    fun setPushNtfyConfig(serverUrl: String, topic: String) {
        val cleanServer = SettingsValueEncoder.encodePushNtfyServerUrl(serverUrl)
        val cleanTopic = SettingsValueEncoder.encodePushNtfyTopic(topic)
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
        val cleanTopic = SettingsValueEncoder.encodePushNtfyTopic(topic)
        prefs.edit().putString(KEY_PUSH_NTFY_TOPIC, cleanTopic).apply()
        _settings.value = _settings.value.copy(pushNtfyTopic = cleanTopic)
    }

    fun setPushRfc8599Enabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PUSH_RFC8599, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(pushRfc8599Enabled = enabled)
    }

    fun setPushWebPushEncrypted(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PUSH_WEBPUSH, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(pushWebPushEncrypted = enabled)
    }

    fun setRecordingConsentEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RECORDING_CONSENT, enabled).apply()
        _settings.value = _settings.value.copy(recordingConsentEnabled = enabled)
    }

    fun isRecordingConsentEnabled(): Boolean = _settings.value.recordingConsentEnabled

    fun setCaptionsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CAPTIONS, enabled).apply()
        _settings.value = _settings.value.copy(captionsEnabled = enabled)
    }

    fun isCaptionsEnabled(): Boolean = _settings.value.captionsEnabled

    fun setCaptionsEngine(engine: CaptionsEngine) {
        prefs.edit().putString(KEY_CAPTIONS_ENGINE, engine.name).apply()
        _settings.value = _settings.value.copy(captionsEngine = engine)
    }

    fun captionsEngine(): CaptionsEngine = _settings.value.captionsEngine

    fun setSlowPhoneCaptions(choice: SlowPhoneCaptions) {
        prefs.edit().putString(KEY_SLOW_PHONE_CAPTIONS, choice.name).apply()
        _settings.value = _settings.value.copy(slowPhoneCaptions = choice)
    }

    fun slowPhoneCaptions(): SlowPhoneCaptions = _settings.value.slowPhoneCaptions

    /** Keeps what is known with the engine/version ([engineKey], opaque) that produced it. */
    fun setCaptionSpeed(record: CaptionSpeedRecord, engineKey: String) {
        prefs.edit()
            .putString(KEY_CAPTION_SPEED, record.speed.name)
            .putString(KEY_CAPTION_SPEED_KEY, engineKey)
            .putInt(KEY_CAPTION_CALLS_BEHIND, record.callsBehind)
            .apply()
        _settings.value = _settings.value.copy(
            captionSpeed = record.speed,
            captionSpeedKey = engineKey,
            captionCallsBehind = record.callsBehind,
        )
    }

    /** Empty when it came from another engine or version: check again. */
    fun captionSpeed(engineKey: String): CaptionSpeedRecord = _settings.value.let {
        if (it.captionSpeedKey == engineKey) CaptionSpeedRecord(it.captionSpeed, it.captionCallsBehind) else CaptionSpeedRecord()
    }

    fun setTranscriptTapEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TRANSCRIPT_TAP, enabled).apply()
        _settings.value = _settings.value.copy(transcriptTapEnabled = enabled)
    }

    fun isTranscriptTapEnabled(): Boolean = _settings.value.transcriptTapEnabled

    fun setSmsSavedSendersOnly(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMS_SAVED_SENDERS_ONLY, SettingsValueEncoder.encodeSmsSavedSendersOnly(enabled)).apply()
        _settings.value = _settings.value.copy(smsSavedSendersOnly = enabled)
    }

    fun setFsiExplainerDismissed(dismissed: Boolean) {
        prefs.edit().putBoolean(KEY_FSI_EXPLAINER_DISMISSED, SettingsValueEncoder.encodeBoolean(dismissed)).apply()
        _settings.value = _settings.value.copy(fsiExplainerDismissed = dismissed)
    }

    /**
     * #489/#624 debug stream master switch: OFF by default, the single runtime
     * source of truth in every variant (no build-type term). This setter is
     * the seam for the person-at-phone toggle (uiapi) and for the
     * authenticated-session auto-enable/auto-off (#507 pattern); it re-syncs
     * the emitter's dispatcher flag immediately so a flip off silences the
     * very next emission.
     */
    fun setDebugEventStreamEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DEBUG_EVENT_STREAM, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(debugEventStreamEnabled = enabled)
        org.evensteven.phone.diagnostics.EvenStevenEvents.setEnabled(
            org.evensteven.phone.diagnostics.EvenStevenEvents.isGateEnabled()
        )
    }

    fun isDebugEventStreamEnabled(): Boolean = _settings.value.debugEventStreamEnabled

    /** Stores the raw value verbatim; unknown strings are preserved, never mapped to a default. Null removes the key (absent). */
    fun setSipEngineChoiceRaw(raw: String?) {
        prefs.edit().putString(KEY_SIP_ENGINE_CHOICE, SettingsValueEncoder.encodeSipEngineChoiceRaw(raw)).apply()
        _settings.value = _settings.value.copy(sipEngineChoiceRaw = raw)
    }

    /** Remembers when an emergency call was made, never its number. */
    fun noteEmergencyCall(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_LAST_EMERGENCY_CALL_MS, nowMs).apply()
    }

    fun isAfterEmergencyCall(nowMs: Long = System.currentTimeMillis()): Boolean =
        EmergencyCallbackWindow.isOpen(prefs.getLong(KEY_LAST_EMERGENCY_CALL_MS, 0L), nowMs)

    fun setScreeningConfig(config: ScreeningConfig) {
        val encoded = ScreeningConfigCodec.encode(config)
        prefs.edit()
            .putBoolean(ScreeningConfigCodec.KEY_ENABLED, encoded[ScreeningConfigCodec.KEY_ENABLED] as Boolean)
            .putString(ScreeningConfigCodec.KEY_ACTIONS, encoded[ScreeningConfigCodec.KEY_ACTIONS] as String)
            .putString(ScreeningConfigCodec.KEY_FOREIGN_PREFIXES, encoded[ScreeningConfigCodec.KEY_FOREIGN_PREFIXES] as String)
            .putString(ScreeningConfigCodec.KEY_EXPLICIT_DENY, encoded[ScreeningConfigCodec.KEY_EXPLICIT_DENY] as String)
            .putString(ScreeningConfigCodec.KEY_EXPLICIT_ALLOW, encoded[ScreeningConfigCodec.KEY_EXPLICIT_ALLOW] as String)
            .putString(ScreeningConfigCodec.KEY_ALLOWED_COUNTRIES, encoded[ScreeningConfigCodec.KEY_ALLOWED_COUNTRIES] as String)
            .putString(ScreeningConfigCodec.KEY_SCAM_CODE_EXCEPTIONS, encoded[ScreeningConfigCodec.KEY_SCAM_CODE_EXCEPTIONS] as String)
            .apply()
        // Re-decode to normalize (trim/drop blanks) exactly as persisted.
        val normalized = ScreeningConfigCodec.decode(encoded)
        _settings.value = _settings.value.copy(
            screeningEnabled = normalized.enabled,
            screeningActions = normalized.actions,
            screeningForeignPrefixes = normalized.foreignPrefixes,
            screeningExplicitDeny = normalized.explicitDeny,
            screeningExplicitAllow = normalized.explicitAllow,
            screeningAllowedCountries = normalized.allowedCountries,
            screeningScamCodeExceptions = normalized.scamCodeExceptions,
        )
        bumpWarnVersion()
    }

    /** #448 SMS screening config, mirrored verbatim from [setScreeningConfig]
     * but writing the SMS codec keys into the SMS prefs file so SMS screening
     * toggles never touch call-screening state (and vice versa). */
    fun setSmsScreeningConfig(config: SmsScreeningConfig) {
        val encoded = SmsScreeningConfigCodec.encode(config)
        smsPrefs.edit()
            .putBoolean(SmsScreeningConfigCodec.KEY_ENABLED, encoded[SmsScreeningConfigCodec.KEY_ENABLED] as Boolean)
            .putBoolean(SmsScreeningConfigCodec.KEY_REJECT_UNKNOWN, encoded[SmsScreeningConfigCodec.KEY_REJECT_UNKNOWN] as Boolean)
            .putBoolean(SmsScreeningConfigCodec.KEY_REJECT_WITHHELD, encoded[SmsScreeningConfigCodec.KEY_REJECT_WITHHELD] as Boolean)
            .putString(SmsScreeningConfigCodec.KEY_FOREIGN_PREFIXES, encoded[SmsScreeningConfigCodec.KEY_FOREIGN_PREFIXES] as String)
            .putString(SmsScreeningConfigCodec.KEY_EXPLICIT_DENY, encoded[SmsScreeningConfigCodec.KEY_EXPLICIT_DENY] as String)
            .putString(SmsScreeningConfigCodec.KEY_EXPLICIT_ALLOW, encoded[SmsScreeningConfigCodec.KEY_EXPLICIT_ALLOW] as String)
            .putString(SmsScreeningConfigCodec.KEY_KEYWORD_RULES, encoded[SmsScreeningConfigCodec.KEY_KEYWORD_RULES] as String)
            .apply()
        // Re-decode to normalize (trim/drop blanks) exactly as persisted.
        val normalized = SmsScreeningConfigCodec.decode(encoded)
        _settings.value = _settings.value.copy(
            smsScreeningEnabled = normalized.enabled,
            smsScreeningRejectUnknown = normalized.rejectUnknown,
            smsScreeningRejectWithheld = normalized.rejectWithheld,
            smsScreeningForeignPrefixes = normalized.foreignPrefixes,
            smsScreeningExplicitDeny = normalized.explicitDeny,
            smsScreeningExplicitAllow = normalized.explicitAllow,
            smsScreeningKeywordRules = normalized.keywordRules,
        )
        bumpWarnVersion()
    }

    // ---- Per-list Texts choices (#448 SMS23 slice C): prefs only. ----

    /** Texts choice stored for one installed list; wrong-type/absent -> OFF (fail-open). */
    fun textsChoice(listId: String): TextsChoice = readTextsChoice(KEY_TEXTS_CHOICE(listId))

    fun setTextsChoice(listId: String, choice: TextsChoice) {
        prefs.edit().putString(KEY_TEXTS_CHOICE(listId), choice.name).apply()
        bumpTextsSignal()
    }

    /** Reset-to-inherited: clear the list's Texts cell so the all-lines default applies. */
    fun removeTextsChoice(listId: String) {
        prefs.edit().remove(KEY_TEXTS_CHOICE(listId)).apply()
        bumpTextsSignal()
    }

    /** Reset-to-inherited for one SIM line of the list: drop its override so the inherited value applies. */
    fun removeSimTexts(subId: Int, listId: String) {
        if (subId < 0) return
        prefs.edit().remove(KEY_TEXTS_SIM(subId, listId)).apply()
        bumpTextsSignal()
    }

    /** Reset-to-inherited LIST LEVEL ONLY: clears the list-wide cell; explicit per-SIM choices (incl OFF) survive untouched. */
    fun resetListToInherited(listId: String) {
        if (listId.isEmpty()) return
        // LIST LEVEL ONLY (scope separation acceptance): clears the list-wide cell;
        // explicit per-SIM choices (incl OFF) SURVIVE untouched.
        prefs.edit().remove(KEY_TEXTS_CHOICE(listId)).apply()
        bumpTextsSignal()
    }

    /**
     * ES958 repair: the list itself is gone, so every Texts key naming it
     * (the list cell and each per-SIM override) is removed with it.
     * Without this the orphaned keys stayed in prefs forever and a
     * future list reusing the id would silently inherit them.
     */
    fun removeTextsChoicesForList(listId: String) {
        if (listId.isEmpty()) return
        val edit = prefs.edit()
        edit.remove(KEY_TEXTS_CHOICE(listId))
        for (key in textsPrefsSnapshot().keys) {
            val k = key as? String ?: continue
            if (!k.startsWith(SIM_PREFIX)) continue
            val rest = k.substring(SIM_PREFIX.length)
            val cut = rest.indexOf('_')
            if (cut > 0 && rest.substring(cut + 1) == listId) edit.remove(k)
        }
        edit.commit()
        bumpTextsSignal()
    }

    /** All-line default Texts choice; wrong-type/absent -> OFF (fail-open). */
    fun allLineDefault(): TextsChoice = readTextsChoice(KEY_TEXTS_ALL_DEFAULT)

    fun setAllLineDefault(choice: TextsChoice) {
        prefs.edit().putString(KEY_TEXTS_ALL_DEFAULT, choice.name).apply()
        bumpTextsSignal()
    }

    /** Per-SIM per-list override; null when absent (no override). Distinguishes list AND subscription (boss958 02:20Z). A key that exists but holds a wrong type or unknown value is malformed: OFF (fail-closed, never unset->inherited) so display and delivery agree. */
    fun simOverride(subId: Int, listId: String): TextsChoice? {
        if (subId < 0) return null
        val values = textsPrefsSnapshot()
        val key = KEY_TEXTS_SIM(subId, listId)
        if (!values.containsKey(key)) return null
        return parseTextsValue(values[key]) ?: TextsChoice.OFF
    }

    fun setSimOverride(subId: Int, listId: String, choice: TextsChoice) {
        if (subId < 0) return
        prefs.edit().putString(KEY_TEXTS_SIM(subId, listId), choice.name).apply()
        bumpTextsSignal()
    }

    fun removeSimOverride(subId: Int, listId: String) {
        if (subId < 0) return
        prefs.edit().remove(KEY_TEXTS_SIM(subId, listId)).apply()
        bumpTextsSignal()
    }

    /**
     * Inherited Texts choice for one list ignoring SIM overrides (what a line falls back to):
     * per-list cell when present else all-line default; absent everywhere -> OFF.
     */
    fun inheritedTextsChoice(listId: String?): TextsChoice =
        textsChoiceChain(textsPrefsSnapshot(), null, listId, allowSim = false) ?: TextsChoice.OFF

    /**
     * ONE shared Texts resolver (ES-SMS23 repair): the effective choice for subscription
     * [subId] against list [listId], computed once and used by dialog/list rendering AND
     * intake matching alike, so display and delivery can never disagree.
     * SIM-per-list override malformed (wrong type or unknown value) -> explicit OFF
     * fail-closed, display and delivery identical; unset -> inherited (per-list cell when
     * present else all-line default); per-list cell missing -> all-line default inherited.
     * A null [subId] resolves the inherited chain only (no SIM step); an invalid
     * subscription (<0 / MAX) is unresolvable -> null, no filtering match at all.
     */
    fun effectiveTextsChoiceFor(subId: Int?, listId: String?): TextsChoice? {
        val s = subId
        if (s != null && (s < 0 || s == Int.MAX_VALUE)) return null
        return textsChoiceChain(textsPrefsSnapshot(), s, listId, allowSim = s != null)
    }

    /** Recompose tick for Texts controls; every Texts write bumps it. */
    val textsSignal: StateFlow<Int> get() = _textsSignal.asStateFlow()

    /**
     * ES-SMS23 open-thread Warn banner decision-state version: bumped by every
     * decision-relevant write (Texts mode/override via [bumpTextsSignal],
     * screening config, contacts/protected save). Persisted banner rows are
     * current only while recorded under this version. The counter lives in the
     * banner store's own prefs file and never rewinds, so a restart or a
     * settings restore cannot resurrect stale decisions.
     */
    val warnVersion: kotlinx.coroutines.flow.StateFlow<Int> get() =
        org.evensteven.phone.sms.TextsWarnBannerStore.versionFlow.asStateFlow()

    fun bumpWarnVersion() {
        org.evensteven.phone.sms.TextsWarnBannerStore.bumpVersion(appContext)
    }

    private fun readTextsChoice(key: String): TextsChoice {
        val raw = textsPrefString(key)
        return TextsChoice.entries.firstOrNull { it.name == raw } ?: TextsChoice.OFF
    }

    private fun bumpTextsSignal() {
        _textsSignal.value = _textsSignal.value + 1
        bumpWarnVersion()
    }

    /**
     * ES-SMS23 restore-split B: the Texts prefs a restore brought back name lists by the ids they
     * had on the phone that made the file, and the restored lists have ids of their own here.
     * Called only after the spam-list part of the restore succeeded: [restoredIds] is read from
     * the store after it (old list id -> the id the list has here), [subsHere] the subscription
     * ids on this phone whose line identity proves the same SIM the file named, [listsHere] every
     * list here after the restore by offer url, [fileSpamPart] the file's spamLists entries, and
     * [subRemap] the identity-proven moves of a file subscription to the subscription the same SIM
     * line has here. [fileTexts], when given, is the file's own Texts keys: only those are
     * remapped and every other Texts key in the prefs is left as the restore left it; without it
     * the prefs themselves are walked (they hold the file's keys after a protected restore).
     * Per-list cells and per-SIM overrides follow their list to the id it has here; the SIM sub id
     * follows its line identity, never the integer alone. A SIM this phone does not have cannot
     * keep its override: its explicit OFF becomes that list's all-lines OFF (fail-closed, never
     * inherited MOVE) and every other choice for it is dropped. A restored list whose file entry
     * carries no id, or whose id found no match, gets Texts OFF. False when a write failed; the
     * caller undoes the whole restore then, so nothing is left inherited.
     */
    internal fun alignTextsKeysAfterSpamRestore(
        restoredIds: Map<String, String>,
        subsHere: Set<Int>,
        listsHere: Map<String, String>,
        fileSpamPart: JSONArray?,
        subRemap: Map<Int, Int> = emptyMap(),
        fileTexts: Map<String, Any?>? = null,
        replaceAll: Boolean = false,
        plainNewUrls: Set<String> = emptySet(),
    ): Boolean {
        if (fileSpamPart == null) {
            // Decision-relevant Texts keys may still have been restored without a
            // spam part: invalidate persisted Warn banners before returning.
            bumpWarnVersion()
            return true
        }
        val values = fileTexts ?: textsPrefsSnapshot()
        val puts = mutableMapOf<String, Any?>()
        val removes = mutableSetOf<String>()
        // The file's entry ids by offer url, to attribute a key whose id the store did not map.
        val hereByOldId = mutableMapOf<String, String>()
        if (fileSpamPart != null) {
            for (i in 0 until fileSpamPart.length()) {
                val e = fileSpamPart.optJSONObject(i) ?: continue
                val url = e.opt("url") as? String ?: continue
                val hereId = listsHere[url] ?: continue
                val old = e.opt("id") as? String ?: continue
                if (old.isNotEmpty()) hereByOldId[old] = hereId
            }
        }
        // Per-list cells follow the list to the id it has here; an id no restored list carries
        // cannot be attributed, so its cell is dropped instead of leaking to another list.
        for ((key, raw) in values) {
            val k = key as? String ?: continue
            if (!k.startsWith(TEXTS_CHOICE_PREFIX)) continue
            val old = k.substring(TEXTS_CHOICE_PREFIX.length)
            val here = restoredIds[old] ?: hereByOldId[old]
            when {
                here == null -> removes += k
                here == old -> if (replaceAll) puts[k] = stagedTextsValue(raw) else Unit
                else -> {
                    removes += k
                    puts[KEY_TEXTS_CHOICE(here)] = stagedTextsValue(raw)
                }
            }
        }
        // Per-SIM overrides: the sub id stays the sub id, only the list id follows the list.
        for ((key, raw) in values) {
            val k = key as? String ?: continue
            if (!k.startsWith(SIM_PREFIX)) continue
            val rest = k.substring(SIM_PREFIX.length)
            val cut = rest.indexOf('_')
            if (cut <= 0) {
                removes += k
                continue
            }
            val sub = rest.substring(0, cut).toIntOrNull()
            val old = rest.substring(cut + 1)
            val here = restoredIds[old] ?: hereByOldId[old]
            // The subscription follows its line identity: a file subscription the identity proves
            // to be another subscription here moves with the SIM line, never by integer alone.
            val hereSub = sub?.let { subRemap[it] ?: it }
            val present = sub != null && (sub in subsHere || sub in subRemap)
            val off = storedIsExplicitOff(raw)
            when {
                !present -> {
                    // A SIM this phone does not have (or cannot be proven to have): its choices are
                    // dropped, and an explicit OFF must not come back as an inherited MOVE, so the
                    // list is off for all lines.
                    // Area6 blocking witness: when the list itself is live-restored under the same
                    // UUID (here == old), per-line local keys for subscriptions absent here are
                    // PRESERVED - the file's unmapped value for an absent subscription is ignored
                    // and the local explicit choice keeps governing that line; default MOVE applies
                    // only to genuinely choice-less lines.
                    val listLiveSameUuid = here != null && here == old
                    if (listLiveSameUuid && prefs.contains(k)) continue
                    removes += k
                    if (off && here != null) puts[KEY_TEXTS_CHOICE(here)] = TextsChoice.OFF.name
                }
                here == null -> removes += k
                here == old && hereSub == sub -> if (replaceAll) puts[KEY_TEXTS_SIM(hereSub!!, here)] = stagedTextsValue(raw) else Unit
                subRemap[sub] != null && hereSub != sub -> {
                    // Area6 additive remap: the identity-mapped subscription's choice moves to
                    // its new line WITHOUT deleting local per-SIM keys under the old integer
                    // when the list itself is live-restored under the same UUID (different SIM
                    // keeps its own explicit choice); otherwise the old file key moves.
                    puts[KEY_TEXTS_SIM(hereSub!!, here)] = stagedTextsValue(raw)
                    val listLiveSameUuid = here != null && here == old
                    if (!(listLiveSameUuid && prefs.contains(k))) removes += k
                }
                else -> {
                    removes += k
                    puts[KEY_TEXTS_SIM(hereSub!!, here)] = stagedTextsValue(raw)
                }
            }
        }
        // A restored list the file cannot tie to a list id gets Texts OFF (no id in the entry, or
        // no match for the id it has); fail-closed beats whatever the file's default would inherit.
        if (fileSpamPart != null) {
            for (i in 0 until fileSpamPart.length()) {
                val e = fileSpamPart.optJSONObject(i) ?: continue
                val url = e.opt("url") as? String ?: continue
                val hereId = listsHere[url] ?: continue
                val oldId = e.opt("id") as? String
                val matched = oldId != null && oldId.isNotEmpty() && restoredIds[oldId] == hereId
                if (!matched) puts[KEY_TEXTS_CHOICE(hereId)] = TextsChoice.OFF.name
            }
        }
        // A list a plain (not authenticated) file just brought in never activates Texts filtering,
        // whatever the local all-line default says: it stays safe OFF.
        for ((url, hereId) in listsHere) {
            if (url in plainNewUrls) puts[KEY_TEXTS_CHOICE(hereId)] = TextsChoice.OFF.name
        }
        if (replaceAll && fileTexts != null) {
            // ES-SMS23 interruption safety: this is the single atomic commit of the staged
            // remapped choices, only now that validation and the SIM/list remap are complete.
            // The file's own value wins even where the list kept its id, the all-line default is
            // reconstructed from the file, and every local Texts key the file does not carry is
            // dropped instead of leaking under an id no list has here.
            val fileAllDefault = fileTexts[TEXTS_ALL_DEFAULT_KEY]
            if (fileAllDefault != null) puts[TEXTS_ALL_DEFAULT_KEY] = stagedTextsValue(fileAllDefault)
            else removes += TEXTS_ALL_DEFAULT_KEY
            for (key in textsPrefsSnapshot().keys) {
                val k = key as? String ?: continue
                if (!isTextsKey(k) || k in fileTexts || k in puts) continue
                // Area6 per-list scoped: local per-SIM keys are preserved unless the file
                // carries that exact key; keys for lists/subscriptions the file does not
                // carry stay untouched (effective choices preserved per line).
                if (k.startsWith(SIM_PREFIX)) continue
                removes += k
            }
        }
        removes.removeAll(puts.keys)
        val edit = prefs.edit()
        removes.forEach { edit.remove(it) }
        puts.forEach { (k, v) ->
            when (v) {
                is String -> edit.putString(k, v)
                is Boolean -> edit.putBoolean(k, v)
                is Int -> edit.putInt(k, v)
                is Long -> edit.putLong(k, v)
                is Float -> edit.putFloat(k, v)
                is Set<*> -> edit.putStringSet(k, v as Set<String>)
            }
        }
        // ES-SMS23 interruption safety seam: a kill injected here (between the staged choices and
        // their single atomic commit) must leave the prior local choices byte-identical or safe
        // OFF; nothing raw unverified is on disk yet.
        textsRemapBeforeCommit?.invoke()
        if (!edit.commit()) return false
        bumpTextsSignal()
        return true
    }

    /**
     * ES958 repair: the restored `screening_actions` rows name SIMs by
     * the file phone's subscription integers, which [restorePrefs]
     * writes verbatim. Rewrites them through the same trusted identity
     * proof the Texts alignment uses ([remapSimLines]): proven rows
     * keep or follow their SIM line, unproven rows drop to the
     * all-lines choice instead of landing on whichever SIM now holds
     * that integer here. Runs on plain files too (no proof map, so
     * every `sim:<int>` row drops). False when the write failed; the
     * restore transaction then undoes the whole restore.
     */
    internal fun remapScreeningAfterRestore(
        trustedSame: Set<Int>,
        subRemap: Map<Int, Int>,
        hereHandles: Set<String>,
        keepSimHandles: Boolean,
        importedLines: Set<String>,
    ): Boolean {
        if (importedLines.isEmpty()) return true
        val raw = textsPrefString(ScreeningConfigCodec.KEY_ACTIONS) ?: return true
        val before = ScreeningActions.decode(raw)
        val after = remapSimLines(before, trustedSame, subRemap, hereHandles, keepSimHandles, importedLines)
        if (after == before) return true
        if (!prefs.edit().putString(ScreeningConfigCodec.KEY_ACTIONS, after.encode()).commit()) return false
        _settings.value = load()
        return true
    }

    /** SharedPreferences.getAll snapshot; a wrong-type store must never crash a Texts read. */
    private fun textsPrefsSnapshot(): Map<String, Any?> = runCatching { prefs.all }.onFailure {
        logTextsPrefsMalformed("category=snapshot_failed")
    }.getOrDefault(emptyMap())

    /** Type-safe String read: ClassCastException on a wrong-type stored value is caught -> unset. */
    private fun textsPrefString(key: String): String? = runCatching { prefs.getString(key, null) }
        .onFailure { logTextsPrefsMalformed("category=string_read_malformed") }
        .getOrDefault(null)

    /**
     * Settings backup (issue #783): every preference of the settings and SMS-screening files
     * as typed entries, minus values that only make sense on this install (push token,
     * custom ringback file). Secrets never live here (they are in SipAccountRepository).
     * A line key holding a SIM handle id (can be the ICCID) only goes into a
     * passphrase-protected file ([includeSimHandles]), as in [RingSettingsRepository.exportBackup].
     * The per-SIM Texts overrides name the SIM card the same way, so they leave a readable file
     * too; before they are left out their explicit OFF becomes the list's all-lines OFF
     * (ES-SMS23 restore-split B), so it survives without the SIM.
     */
    fun exportPrefs(includeSimHandles: Boolean): JSONObject = JSONObject()
        .put("settings", typedPrefs(textsForBackup(screeningForBackup(exportPrefsBase(includeSimHandles), includeSimHandles), includeSimHandles)))
        .put("smsScreening", typedPrefs(smsPrefs.all))

    /**
     * ES-PEI23 c1 privacy repair: the selected outgoing line is a SIM handle in a
     * readable file only inside a passphrase-protected backup ([includeSimHandles]);
     * a plain export strips the key entirely (fail-safe: no line, restore default),
     * while SIP lines are stable identities and stay.
     */
    private fun exportPrefsBase(includeSimHandles: Boolean): Map<String, Any?> {
        val snapshot = prefs.all
        if (includeSimHandles) return snapshot
        val raw = snapshot[KEY_SELECTED_LINE]
        val line = (raw as? String)?.let { CallLineId.fromStorageKey(it) }
        // Retain only a valid SIP choice in a readable file; a SIM handle
        // (including a malformed/truncated sim2:/sim: raw handle) is stripped.
        if (line is CallLineId.Sip) return snapshot
        return snapshot.filterKeys { it != KEY_SELECTED_LINE }
    }

    /**
     * ES-SMS23 restore-split B plain backup: the per-SIM Texts overrides are left out of a
     * readable file, but an explicit OFF among them must not become an inherited MOVE on the
     * phone that restores it. So before those keys are dropped, every stored OFF (and every
     * override the shared chain would resolve as OFF fail-closed) is escalated to the list's
     * all-lines OFF in the file itself. Typed addresses keep leaving plain backups as before.
     */
    private fun textsForBackup(prefs: Map<String, Any?>, includeSimHandles: Boolean): Map<String, Any?> {
        if (includeSimHandles) return prefs
        val out = prefs.toMutableMap()
        for ((key, raw) in prefs) {
            val k = key as? String ?: continue
            if (!k.startsWith(SIM_PREFIX)) continue
            val rest = k.substring(SIM_PREFIX.length)
            val cut = rest.indexOf('_')
            if (cut <= 0) continue
            val listId = rest.substring(cut + 1)
            if (listId.isNotEmpty() && storedIsExplicitOff(raw)) out[KEY_TEXTS_CHOICE(listId)] = TextsChoice.OFF.name
        }
        out.keys.removeAll { it.startsWith(SIM_PREFIX) }
        return out
    }

    /** ES-SMS23 restore-split B: a stored Texts value the shared chain resolves as explicit OFF fail-closed. */
    private fun storedIsExplicitOff(raw: Any?): Boolean {
        val parsed = parseTextsValue(raw)
        return parsed == TextsChoice.OFF || raw == null || parsed == null
    }

    /** ES-SMS23 interruption safety: a staged file Texts value is committed only as a valid enum name, never raw unverified. */
    private fun stagedTextsValue(raw: Any?): String = parseTextsValue(raw)?.name ?: TextsChoice.OFF.name

    /** True when [backup] parses completely; used to validate before any write. */
    fun canRestorePrefs(backup: JSONObject): Boolean = runCatching {
        parseTyped(backup.getJSONObject("settings"))
        parseTyped(backup.optJSONObject("smsScreening") ?: JSONObject())
    }.isSuccess

    /** Captures both preference files and the theme; the returned action puts them back after a failed restore. */
    fun checkpoint(): () -> Unit {
        val main = PrefsCheckpoint(prefs)
        val sms = PrefsCheckpoint(smsPrefs)
        val theme = shellPreferences.themeMode
        return {
            main.rollback()
            sms.rollback()
            shellPreferences.themeMode = theme
            _settings.value = load()
        }
    }

    /**
     * Replaces both preference files with [backup] (from [exportPrefs]) and reloads state. False
     * when it is unusable or a write failed; the caller then undoes it with [checkpoint].
     * A file without a passphrase carries no SIM handles, so with [keepSimHandles] the call
     * screening choices for the ones on this phone stay. No lookup is turned on, whatever
     * the file says ([screeningAfterRestore]).
     */
    fun restorePrefs(
        backup: JSONObject,
        keepSimHandles: Boolean,
        listsInFile: Boolean = (backup.optJSONArray("spamLists")?.length() ?: 0) > 0,
    ): Boolean {
        val main = backup.optJSONObject("settings") ?: return false
        val sms = backup.optJSONObject("smsScreening") ?: JSONObject()
        val parsed = try { parseTyped(main) } catch (_: Exception) { return false }
        // ES-PEI23 c1 plain-import selected-line handling: a readable file never
        // carries a SIM handle, but a legacy plain import may embed the key; it is
        // stripped/ignored without changing the flag semantics, and the local
        // selected line stays (a foreign SIM handle in the file never overrides).
        val parsedPlain = if (keepSimHandles) parsed.filterKeys { it != KEY_SELECTED_LINE } else parsed
        val mainOps = screeningAfterRestore(parsedPlain, current.screeningActions, keepSimHandles)
        val smsOps = try { parseTyped(sms) } catch (_: Exception) { return false }
        val keep = prefs.all.filterKeys(::isDeviceOnlyKey)
        // ES-SMS23 restore-split B conservative: a plain import never activates Texts filtering.
        // The local Texts choices stay as they are; the file's follow only the aligned spam-list
        // path with its id remap, never clear-then-adopt. Without lists in the spam part even a
        // protected file's MOVE defaults are left out (OFF stays fail-closed).
        val localTexts = prefs.all.filterKeys(::isTextsKey)
        val fileTexts = parsed.filterKeys(::isTextsKey)
        val listsRestored = listsInFile
        // ES-SMS23 interruption safety: the file's raw Texts values are never committed here.
        // While the SIM/list remap has not run they stay staged, so this window keeps the prior
        // local choices byte-identical (a plain import) or safe OFF, never raw unverified file
        // values; the remapped choices are committed atomically in the single prefs commit of the
        // alignment step, only after validation and the remap are complete.
        val textsOps: Map<String, Any?> = when {
            keepSimHandles -> emptyMap()
            listsRestored -> localTexts
            else -> fileTexts.filterValues { it == TextsChoice.OFF.name }
        }
        val merged = mainOps.filterKeys { !isTextsKey(it) }.toMutableMap<String, Any?>().apply {
            putAll(if (keepSimHandles) localTexts else textsOps)
            if (keepSimHandles) {
                prefs.all[KEY_SELECTED_LINE]?.let { put(KEY_SELECTED_LINE, it) }
            }
        }
        if (!prefs.edit().clear().putAll(merged + keep).commit()) return false
        if (!smsPrefs.edit().clear().putAll(smsOps).commit()) return false
        shellPreferences.themeMode = runCatching {
            ThemeMode.valueOf(mainOps["theme_mode"] as? String ?: "")
        }.getOrDefault(ThemeMode.SYSTEM)
        _settings.value = load()
        // A restore commits decision-relevant prefs (screening actions, SMS
        // screening, Texts keys): invalidate persisted Warn banners same frame.
        bumpWarnVersion()
        return true
    }

    private fun typedPrefs(all: Map<String, *>): JSONObject {
        val out = JSONObject()
        for ((k, v) in all) {
            if (isDeviceOnlyKey(k)) continue
            val entry = when (v) {
                is Boolean -> JSONObject().put("t", "b").put("v", v)
                is String -> JSONObject().put("t", "s").put("v", v)
                is Int -> JSONObject().put("t", "i").put("v", v)
                is Long -> JSONObject().put("t", "l").put("v", v)
                is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
                is Set<*> -> JSONObject().put("t", "set").put("v", JSONArray(v.map { it.toString() }))
                else -> continue
            }
            out.put(k, entry)
        }
        return out
    }

    private fun parseTyped(obj: JSONObject): Map<String, Any> {
        val out = HashMap<String, Any>()
        for (k in obj.keys()) {
            if (isDeviceOnlyKey(k)) continue
            val e = obj.getJSONObject(k)
            out[k] = when (e.getString("t")) {
                "b" -> e.getBoolean("v")
                "s" -> e.getString("v")
                "i" -> e.getInt("v")
                "l" -> e.getLong("v")
                "f" -> e.getDouble("v").toFloat()
                "set" -> e.getJSONArray("v").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                else -> throw IllegalArgumentException("type")
            }
        }
        return out
    }

    fun getOrCreatePushToken(): String = getOrCreatePushToken(null)

    fun getOrCreatePushToken(distributorPackage: String?): String {
        val pkg = distributorPackage?.takeIf { it.isNotBlank() }
            ?: _settings.value.pushDistributorPackage.takeIf { it.isNotBlank() }
        if (pkg == null) {
            val legacyExisting = prefs.getString(KEY_PUSH_UP_TOKEN, null)
            if (!legacyExisting.isNullOrBlank()) return legacyExisting
            val legacyCreated = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_PUSH_UP_TOKEN, legacyCreated).apply()
            return legacyCreated
        }
        val key = KEY_PUSH_UP_TOKEN_PER_DISTRIBUTOR(pkg)
        val existing = prefs.getString(key, null)
        if (!existing.isNullOrBlank()) return existing
        val legacy = prefs.getString(KEY_PUSH_UP_TOKEN, null)
        if (!legacy.isNullOrBlank()) {
            // Migration-safe: adopt the legacy single token once - the legacy key
            // is consumed so the NEXT distributor mints its own fresh token
            // (per-registration tokens, spec: "the token is different for each
            // registration"); the first-touch distributor keeps working.
            prefs.edit().putString(key, legacy).remove(KEY_PUSH_UP_TOKEN).apply()
            return legacy
        }
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(key, created).apply()
        return created
    }

    companion object {
        private const val PREFS_NAME = "evensteven_settings"
        private const val SMS_PREFS_NAME = "evensteven_sms_screening"

        /** Pure Texts resolution over a prefs snapshot (boss958: SIM override distinguishes list and subscription); single source is [textsChoiceChain]. */
        fun resolveTextsChoice(subId: Int?, listId: String?, values: Map<String, Any?>): TextsChoice? {
            val s = subId ?: return null
            if (!knownSubscription(s)) return null
            return textsChoiceChain(values, s, listId, allowSim = true)
        }

        fun textsChoiceFrom(values: Map<String, Any?>, listId: String): TextsChoice {
            val raw = runCatching { values[KEY_TEXTS_CHOICE(listId)] as? String }.onFailure {
                logTextsPrefsMalformed("category=cell_read_malformed")
            }.getOrDefault(null)
            return TextsChoice.entries.firstOrNull { it.name == raw } ?: TextsChoice.OFF
        }

        fun allLineDefaultFrom(values: Map<String, Any?>): TextsChoice {
            val raw = runCatching { values[KEY_TEXTS_ALL_DEFAULT] as? String }.onFailure {
                logTextsPrefsMalformed("category=default_read_malformed")
            }.getOrDefault(null)
            return TextsChoice.entries.firstOrNull { it.name == raw } ?: TextsChoice.OFF
        }

        fun simOverrideFrom(values: Map<String, Any?>, subId: Int, listId: String): TextsChoice? {
            if (!knownSubscription(subId)) return null
            val key = KEY_TEXTS_SIM(subId, listId)
            if (!values.containsKey(key)) return null
            val raw = runCatching { values[key] as? String }.onFailure {
                logTextsPrefsMalformed("category=sim_read_malformed")
            }.getOrDefault(null)
            return TextsChoice.entries.firstOrNull { it.name == raw } ?: TextsChoice.OFF
        }

        private fun knownSubscription(subId: Int?): Boolean =
            subId != null && subId >= 0 && subId != Int.MAX_VALUE
        private const val KEY_LAST_EMERGENCY_CALL_MS = "last_emergency_call_ms"
        private const val KEY_DYNAMIC_COLOR = SettingsSnapshotMapper.KEY_DYNAMIC_COLOR
        private const val KEY_FORCE_EMERGENCY_SIM = SettingsSnapshotMapper.KEY_FORCE_EMERGENCY_SIM
        private const val KEY_EMERGENCY_NO_SIM_LINE = SettingsSnapshotMapper.KEY_EMERGENCY_NO_SIM_LINE
        private const val KEY_EMERGENCY_LINE_FAIL_LINE = SettingsSnapshotMapper.KEY_EMERGENCY_LINE_FAIL_LINE
        private const val KEY_EMERGENCY_ALLOW_UNENCRYPTED = SettingsSnapshotMapper.KEY_EMERGENCY_ALLOW_UNENCRYPTED
        private const val KEY_EMERGENCY_ALLOW_PATH_SKIP = SettingsSnapshotMapper.KEY_EMERGENCY_ALLOW_PATH_SKIP
        private const val KEY_LIST_TAP_BEHAVIOR = SettingsSnapshotMapper.KEY_LIST_TAP_BEHAVIOR
        private const val KEY_DIALPAD_BUTTON_MODE = SettingsSnapshotMapper.KEY_DIALPAD_BUTTON_MODE
        private const val KEY_DIALPAD_SKIN = SettingsSnapshotMapper.KEY_DIALPAD_SKIN
        private const val KEY_OPEN_DIALPAD_ON_START = SettingsSnapshotMapper.KEY_OPEN_DIALPAD_ON_START
        private const val KEY_AUDIO_CODECS = SettingsSnapshotMapper.KEY_AUDIO_CODECS
        private const val KEY_SELECTED_LINE = SettingsSnapshotMapper.KEY_SELECTED_LINE
        private const val KEY_HAS_EVER_SELECTED = SettingsSnapshotMapper.KEY_HAS_EVER_SELECTED
        private const val KEY_BATTERY_EXEMPTION_ASKED = SettingsSnapshotMapper.KEY_BATTERY_EXEMPTION_ASKED
        private const val KEY_LAST_MESSAGE_SENDER = SettingsSnapshotMapper.KEY_LAST_MESSAGE_SENDER
        private const val KEY_AUTO_START_BOOT = SettingsSnapshotMapper.KEY_AUTO_START_BOOT
        private const val KEY_GLYPH_ENABLED = SettingsSnapshotMapper.KEY_GLYPH_ENABLED
        private const val KEY_RINGBACK_ENABLED = SettingsSnapshotMapper.KEY_RINGBACK_ENABLED
        private const val KEY_RINGBACK_PATH = SettingsSnapshotMapper.KEY_RINGBACK_PATH
        private const val KEY_RINGBACK_NAME = SettingsSnapshotMapper.KEY_RINGBACK_NAME
        private const val KEY_EMBEDDED_TS_ENABLED = SettingsSnapshotMapper.KEY_EMBEDDED_TS_ENABLED
        private const val KEY_EMBEDDED_TS_HOSTNAME = SettingsSnapshotMapper.KEY_EMBEDDED_TS_HOSTNAME
        private const val KEY_EMBEDDED_TS_CONTROL_URL = SettingsSnapshotMapper.KEY_EMBEDDED_TS_CONTROL_URL
        private const val KEY_PUSH_ENABLED = SettingsSnapshotMapper.KEY_PUSH_ENABLED
        private const val KEY_PUSH_MODE = SettingsSnapshotMapper.KEY_PUSH_MODE
        private const val KEY_PUSH_WAKE_CHOICE = SettingsSnapshotMapper.KEY_PUSH_WAKE_CHOICE
        private const val KEY_PUSH_DISTRIBUTOR = SettingsSnapshotMapper.KEY_PUSH_DISTRIBUTOR
        private const val KEY_PUSH_UNIFIED_ENDPOINT = SettingsSnapshotMapper.KEY_PUSH_UNIFIED_ENDPOINT
        private const val KEY_PUSH_NTFY_SERVER_URL = SettingsSnapshotMapper.KEY_PUSH_NTFY_SERVER_URL
        private const val KEY_PUSH_NTFY_TOPIC = SettingsSnapshotMapper.KEY_PUSH_NTFY_TOPIC
        private const val KEY_PUSH_RFC8599 = SettingsSnapshotMapper.KEY_PUSH_RFC8599
        private const val KEY_PUSH_WEBPUSH = SettingsSnapshotMapper.KEY_PUSH_WEBPUSH
        private const val KEY_RECORDING_CONSENT = SettingsSnapshotMapper.KEY_RECORDING_CONSENT
        private const val KEY_CAPTIONS = SettingsSnapshotMapper.KEY_CAPTIONS
        private const val KEY_CAPTIONS_ENGINE = SettingsSnapshotMapper.KEY_CAPTIONS_ENGINE
        private const val KEY_SLOW_PHONE_CAPTIONS = SettingsSnapshotMapper.KEY_SLOW_PHONE_CAPTIONS
        private const val KEY_CAPTION_SPEED = SettingsSnapshotMapper.KEY_CAPTION_SPEED
        private const val KEY_CAPTION_SPEED_KEY = SettingsSnapshotMapper.KEY_CAPTION_SPEED_KEY
        private const val KEY_CAPTION_CALLS_BEHIND = SettingsSnapshotMapper.KEY_CAPTION_CALLS_BEHIND
        private const val KEY_TRANSCRIPT_TAP = SettingsSnapshotMapper.KEY_TRANSCRIPT_TAP
        private const val KEY_SMS_SAVED_SENDERS_ONLY = SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY
        private const val KEY_FSI_EXPLAINER_DISMISSED = SettingsSnapshotMapper.KEY_FSI_EXPLAINER_DISMISSED
        private const val KEY_DEBUG_EVENT_STREAM = SettingsSnapshotMapper.KEY_DEBUG_EVENT_STREAM
        private const val KEY_SIP_ENGINE_CHOICE = SettingsSnapshotMapper.KEY_SIP_ENGINE_CHOICE
        private const val KEY_PUSH_UP_TOKEN = "push_up_token"
        private const val KEY_EMBEDDED_TS_RESTORED_SIGNIN_PENDING = "embedded_ts_restored_signin_pending"
        /** Not exported and kept across a restore: they describe this install, not the user's choices. */
        private val DEVICE_ONLY_KEYS = setOf(
            // Speed is measured on this phone, and agreeing to store audio is
            // agreeing on this phone: a backup must carry neither to another one.
            KEY_SLOW_PHONE_CAPTIONS,
            KEY_CAPTION_SPEED,
            KEY_CAPTION_SPEED_KEY,
            KEY_CAPTION_CALLS_BEHIND,
            KEY_PUSH_UP_TOKEN,
            KEY_RINGBACK_ENABLED,
            KEY_RINGBACK_PATH,
            KEY_RINGBACK_NAME,
            KEY_EMBEDDED_TS_RESTORED_SIGNIN_PENDING,
            // A restore must not close the after-emergency window, nor a backup carry it.
            KEY_LAST_EMERGENCY_CALL_MS,
            // Android's battery exemption belongs to this phone: a restored one must still ask.
            KEY_BATTERY_EXEMPTION_ASKED,
        )

        private fun KEY_PUSH_UP_TOKEN_PER_DISTRIBUTOR(pkg: String): String = "$KEY_PUSH_UP_TOKEN:$pkg"

        /** Push tokens exist once per distributor (`push_up_token:<package>`), so match the prefix too. */
        private fun isDeviceOnlyKey(key: String): Boolean =
            key in DEVICE_ONLY_KEYS || key.startsWith("$KEY_PUSH_UP_TOKEN:")
    }
}
