package org.evensteven.phone.data

import android.content.Context
import org.evensteven.phone.data.backup.PrefsCheckpoint
import org.evensteven.phone.data.backup.putAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.ContactListStyle
import org.evensteven.phone.model.GroupRepeatCalls
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice
import org.evensteven.phone.routing.RoutingPolicy
import org.evensteven.phone.screening.EmergencyCallbackWindow
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.SmsScreeningConfig
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.npuEngineBundled
import org.evensteven.shell.settings.ShellPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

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

class SettingsRepository(
    context: Context,
    /**
     * #834 NPU gate: live captions only on phones with a supported NPU.
     * A non-null [captionsSupported] lambda (tests) is a known verdict on
     * every read; without one the [captionsSupportState] flow decides,
     * so an unknown hardware check is distinguishable from unsupported.
     */
    private val captionsSupported: (() -> Boolean)? = null,
    private val captionsSupportState: StateFlow<LiveCaptionsSupport.State> = LiveCaptionsSupport.state,
    private val captionsScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
    // The test recorder writes both sides of a call as plain audio files. A
    // release build ignores its switch, also one saved by an earlier lab build.
    // Off unless the caller allows it; EvenStevenApp does so in lab builds only.
    private val transcriptTapAllowed: Boolean = false,
    /**
     * A build without the caption engine says nothing about the phone: captions
     * are off while it runs, but the stored choice stays for the next build.
     */
    private val captionsEngineInBuild: Boolean = npuEngineBundled(),
) {

    private fun captionsState(): LiveCaptionsSupport.State =
        captionsSupported?.let { if (it()) LiveCaptionsSupport.State.SUPPORTED else LiveCaptionsSupport.State.UNSUPPORTED }
            ?: captionsSupportState.value

    private fun captionsSupportedNow(): Boolean =
        captionsState() == LiveCaptionsSupport.State.SUPPORTED

    /** A known unsupported phone: switch captions off in memory and, if the phone is the reason, on disk. */
    private fun applyKnownUnsupportedCaptions() {
        if (_settings.value.captionsEnabled) {
            if (captionsEngineInBuild) prefs.edit().putBoolean(KEY_CAPTIONS, false).apply()
            _settings.value = _settings.value.copy(captionsEnabled = false)
        }
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val smsPrefs = context.applicationContext.getSharedPreferences(SMS_PREFS_NAME, Context.MODE_PRIVATE)

    private val shellPreferences = ShellPreferences(context)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _textsSignal = MutableStateFlow(0)
    val textsSignal: StateFlow<Int> = _textsSignal.asStateFlow()

    val current: AppSettings get() = _settings.value

    init {
        if (captionsSupported == null) {
            // Follow the hardware verdict: a known unsupported persists
            // captions off; unknown persisted nothing (see load), and a
            // supported verdict re-exposes the stored choice as-is.
            captionsScope.launch {
                captionsSupportState.collect { state ->
                    if (state == LiveCaptionsSupport.State.UNSUPPORTED) {
                        applyKnownUnsupportedCaptions()
                    }
                }
            }
        }
    }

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
        val snapshot = base.copy(
            transcriptTapEnabled = transcriptTapAllowed && base.transcriptTapEnabled,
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
        if (captionsState() == LiveCaptionsSupport.State.UNSUPPORTED) {
            // Captions stay off without a supported NPU: a stored true (an
            // earlier version, a restored backup or the lab default) is
            // persisted false once, so the user is asked again later.
            // A release install that never stored a choice gets the same
            // recorded false once: the unsupported verdict is on disk, so a
            // later build or restore cannot mistake the missing key for an
            // untouched choice, and the toggle's own setTrue refusal still
            // writes nothing (changes nothing but the verdict's record).
            // UNKNOWN is different: persist nothing - writing false while
            // the hardware check is still running would switch a
            // supported phone's captions off after every app/OS update.
            // The stored choice stays in memory and on disk until the
            // verdict lands (applyKnownUnsupportedCaptions then, or the
            // supported switch reads it back).
            if (captionsEngineInBuild && (base.captionsEnabled || !prefs.contains(KEY_CAPTIONS)))
                prefs.edit().putBoolean(KEY_CAPTIONS, false).apply()
            return snapshot.copy(captionsEnabled = false)
        }
        return snapshot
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

    fun setGroupRepeatCalls(choice: GroupRepeatCalls) {
        prefs.edit().putString(KEY_CONTACTS_RECENTS_GROUP_REPEAT_CALLS, SettingsValueEncoder.encodeGroupRepeatCalls(choice)).apply()
        _settings.value = _settings.value.copy(groupRepeatCalls = choice)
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

    // ---- Texts choice storage (PR-2 #958 texts spam protection) ----

    fun textsChoice(listId: String): TextsChoice = readTextsChoice(textsChoiceKey(listId))

    fun setTextsChoice(listId: String, choice: TextsChoice) {
        prefs.edit().putString(textsChoiceKey(listId), choice.name).apply()
        bumpTextsSignal()
    }

    /** Reset-to-inherited: clear the list's Texts cell so the all-lines default applies. */
    fun removeTextsChoice(listId: String) {
        prefs.edit().remove(textsChoiceKey(listId)).apply()
        bumpTextsSignal()
    }

    /** All-lines default Texts choice; wrong-type/absent -> OFF (fail-open default, fail-closed malformed). */
    fun allLineDefaultTextsChoice(): TextsChoice = readTextsChoice(TEXTS_ALL_DEFAULT_KEY)

    fun setAllLineDefaultTextsChoice(choice: TextsChoice) {
        prefs.edit().putString(TEXTS_ALL_DEFAULT_KEY, choice.name).apply()
        bumpTextsSignal()
    }

    /** Effective Texts choice: per-list over all-lines default. Absent falls through. Malformed => OFF. */
    fun effectiveTextsChoice(listId: String?): TextsChoice =
        resolveTextsChoice(textsPrefsSnapshot(), listId)

    private fun readTextsChoice(key: String): TextsChoice {
        val values = textsPrefsSnapshot()
        if (!values.containsKey(key)) return TextsChoice.OFF
        return parseTextsValue(values[key]) ?: TextsChoice.OFF
    }

    private fun bumpTextsSignal() {
        _textsSignal.value = _textsSignal.value + 1
    }

    private fun textsPrefsSnapshot(): Map<String, Any?> = runCatching { prefs.all }.onFailure {
        try { android.util.Log.w("EvenStevenSettings", "TEXTS_PREFS category=snapshot_failed") } catch (_: Throwable) {}
    }.getOrDefault(emptyMap())

    /**
     * Remap texts-choice keys after a spam-list restore. Only the file's own texts keys are
     * remapped; other local texts keys remain untouched (unless replaceAllLocal=false, default).
     * Interruption-safe: stage + validate, invoke seam, then single atomic commit. On commit
     * failure returns false (caller rolls back).
     */
    internal fun alignTextsKeysAfterSpamRestore(
        restoredIds: Map<String, String>,
        fileTexts: Map<String, Any?>,
    ): Boolean {
        val staged = remapTextsChoiceKeys(fileTexts, restoredIds)
        // Build atomic update: remove stale old-id keys; apply remapped keys.
        val edit = prefs.edit()
        for ((k, _) in fileTexts) {
            if (!isTextsChoiceKey(k)) continue
            if (k != TEXTS_ALL_DEFAULT_KEY) {
                val oldId = k.removePrefix("sms_texts_choice_")
                val newId = restoredIds[oldId]
                if (newId == null || textsChoiceKey(newId) != k) {
                    edit.remove(k)
                }
            }
        }
        // When file carries no all-lines default key, preserve local default (absence means no change).
        // When it does carry it, staged contains normalized value (including malformed=>OFF).
        for ((k, v) in staged) {
            edit.putString(k, v as String)
        }
        // Interruption safety seam: tests may throw here to simulate kill between stage and commit.
        textsRemapBeforeCommit?.invoke()
        if (!edit.commit()) return false
        bumpTextsSignal()
        return true
    }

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
        prefs.edit().remove("push_up_token:$distributorPackage").remove("push_up_token_adopted:$distributorPackage").apply()
    }

    fun tokenAdoptedFromLegacy(distributorPackage: String, token: String): Boolean =
        token.isNotBlank() && token == prefs.getString("push_up_token_adopted:$distributorPackage", null)

    fun saveSwitchPending(state: org.evensteven.phone.push.PushSettingsProvider.SwitchPendingState?) {
        val encoded = state?.let {
            listOf(
                it.distributors.joinToString(","),
                it.target,
                it.epoch.toString(),
                it.endpointReceived.toString(),
                it.armEpoch.toString(),
                it.deviceToken,
            ).joinToString("|")
        } ?: ""
        prefs.edit().putString(KEY_PUSH_SWITCH_PENDING, encoded).apply()
    }

    fun loadSwitchPending(): org.evensteven.phone.push.PushSettingsProvider.SwitchPendingState? {
        val raw = prefs.getString(KEY_PUSH_SWITCH_PENDING, null) ?: return null
        if (raw.isBlank()) return null
        val parts = raw.split("|", limit = 6)
        val distributors = parts.getOrNull(0).orEmpty().split(",").filter { it.isNotBlank() }
        val target = parts.getOrNull(1).orEmpty()
        val epoch = parts.getOrNull(2)?.toIntOrNull() ?: 0
        val endpointReceived = parts.getOrNull(3)?.toBoolean() ?: false
        val armEpoch = parts.getOrNull(4)?.toIntOrNull() ?: -1
        val deviceToken = parts.getOrNull(5).orEmpty()
        return org.evensteven.phone.push.PushSettingsProvider.SwitchPendingState(
            distributors = distributors,
            target = target,
            epoch = epoch,
            endpointReceived = endpointReceived,
            armEpoch = armEpoch,
            deviceToken = deviceToken,
        )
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
        // Without a supported NPU nothing may turn captions on (unknown
        // counts as not yet); off always works and always persists.
        if (enabled && !captionsSupportedNow()) return
        prefs.edit().putBoolean(KEY_CAPTIONS, enabled).apply()
        _settings.value = _settings.value.copy(captionsEnabled = enabled)
    }

    fun isCaptionsEnabled(): Boolean =
        _settings.value.captionsEnabled && captionsSupportedNow()

    fun setSlowPhoneCaptions(choice: SlowPhoneCaptions) {
        prefs.edit().putString(KEY_SLOW_PHONE_CAPTIONS, choice.name).apply()
        _settings.value = _settings.value.copy(slowPhoneCaptions = choice)
    }

    fun slowPhoneCaptions(): SlowPhoneCaptions = _settings.value.slowPhoneCaptions

    fun setTranscriptTapEnabled(enabled: Boolean) {
        if (!transcriptTapAllowed) return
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

    /**
     * #1382 contact-list display style. Persisted under contact_list_style and applied at
     * once: the settings StateFlow emits the new value immediately, no restart needed.
     */
    fun setContactListStyle(style: ContactListStyle) {
        prefs.edit().putString(KEY_CONTACT_LIST_STYLE, SettingsValueEncoder.encodeContactListStyle(style)).apply()
        _settings.value = _settings.value.copy(contactListStyle = style)
    }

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
    }

    /**
     * Settings backup (issue #783): every preference of the settings and SMS-screening files
     * as typed entries, minus values that only make sense on this install (push token,
     * custom ringback file). Secrets never live here (they are in SipAccountRepository).
     * A line key holding a SIM handle id (can be the ICCID) only goes into a
     * passphrase-protected file ([includeSimHandles]), as in [RingSettingsRepository.exportBackup].
     */
    fun exportPrefs(includeSimHandles: Boolean): JSONObject = JSONObject()
        .put("settings", typedPrefs(screeningForBackup(lineKeysForBackup(prefs.all, includeSimHandles), includeSimHandles)))
        .put("smsScreening", typedPrefs(smsPrefs.all))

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
    fun restorePrefs(backup: JSONObject, keepSimHandles: Boolean, listsInFile: Boolean = false): Boolean {
        val main = backup.optJSONObject("settings") ?: return false
        val sms = backup.optJSONObject("smsScreening") ?: JSONObject()
        val parsed = try { parseTyped(main) } catch (_: Exception) { return false }
        // #1588 plain import: a readable file never carries a SIM handle in a line key, so a
        // legacy one that embeds it has the key dropped before the merge instead of landing here.
        val imported = if (keepSimHandles) plainImportLineKeys(parsed) else parsed
        val mainOps = screeningAfterRestore(imported, current.screeningActions, keepSimHandles)
        val smsOps = try { parseTyped(sms) } catch (_: Exception) { return false }
        val keep = prefs.all.filterKeys(::isDeviceOnlyKey)
        val localTexts = prefs.all.filterKeys(::isTextsChoiceKey)
        val fileTexts = parsed.filterKeys(::isTextsChoiceKey)
        // Conservative / interruption-safe:
        // - Plain import (keepSimHandles true): never activate Texts filtering from file; keep local.
        // - Protected restore: do NOT apply file per-list keys by old IDs (can be wrong phone's IDs).
        //   Keep local texts. Accept file all-lines default only as normalized value (malformed => OFF).
        //   Per-list file keys are remapped+committed atomically by alignTextsKeysAfterSpamRestore after
        //   spam-list restore (or after prefs restore when no spam list part but texts keys exist).
        val textsOps: Map<String, Any?> = if (keepSimHandles) {
            // Plain import: never activate Texts filtering from file.
            localTexts
        } else {
            // Protected restore: keep local texts now; alignment commits file texts atomically
            // (remapped per-list + normalized all-lines default) after spam restore / as its own step.
            localTexts
        }
        val merged = mainOps.filterKeys { !isTextsChoiceKey(it) }.toMutableMap<String, Any?>().apply {
            putAll(textsOps)
        }
        if (keepSimHandles) {
            // #1588: a plain file never decides a SIM line, and a scrubbed one leaves the key out
            // entirely, so this phone's own line keys stay where the file has nothing to say.
            for (key in listOf(KEY_SELECTED_LINE, KEY_EMERGENCY_NO_SIM_LINE, KEY_EMERGENCY_LINE_FAIL_LINE)) {
                if (!merged.containsKey(key)) prefs.all[key]?.let { merged[key] = it }
            }
        }
        if (!prefs.edit().clear().putAll(merged + keep).commit()) return false
        if (!smsPrefs.edit().clear().putAll(smsOps).commit()) return false
        shellPreferences.themeMode = runCatching {
            ThemeMode.valueOf(mainOps["theme_mode"] as? String ?: "")
        }.getOrDefault(ThemeMode.SYSTEM)
        _settings.value = load()
        bumpTextsSignal()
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
            // Fault H5: remember the adopted legacy value so stale echoes from
            // pre-migration registrations sharing it can be told from the
            // current distributor's own callbacks.
            prefs.edit().putString(key, legacy).putString("push_up_token_adopted:$pkg", legacy).remove(KEY_PUSH_UP_TOKEN).apply()
            return legacy
        }
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(key, created).apply()
        return created
    }

    companion object {
        private const val PREFS_NAME = "evensteven_settings"
        private const val SMS_PREFS_NAME = "evensteven_sms_screening"
        private const val KEY_LAST_EMERGENCY_CALL_MS = "last_emergency_call_ms"
        private const val KEY_DYNAMIC_COLOR = SettingsSnapshotMapper.KEY_DYNAMIC_COLOR
        private const val KEY_FORCE_EMERGENCY_SIM = SettingsSnapshotMapper.KEY_FORCE_EMERGENCY_SIM
        private const val KEY_EMERGENCY_NO_SIM_LINE = SettingsSnapshotMapper.KEY_EMERGENCY_NO_SIM_LINE
        private const val KEY_EMERGENCY_LINE_FAIL_LINE = SettingsSnapshotMapper.KEY_EMERGENCY_LINE_FAIL_LINE
        private const val KEY_EMERGENCY_ALLOW_UNENCRYPTED = SettingsSnapshotMapper.KEY_EMERGENCY_ALLOW_UNENCRYPTED
        private const val KEY_EMERGENCY_ALLOW_PATH_SKIP = SettingsSnapshotMapper.KEY_EMERGENCY_ALLOW_PATH_SKIP
        private const val KEY_LIST_TAP_BEHAVIOR = SettingsSnapshotMapper.KEY_LIST_TAP_BEHAVIOR
        private const val KEY_CONTACT_LIST_STYLE = SettingsSnapshotMapper.KEY_CONTACT_LIST_STYLE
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
        private const val KEY_SLOW_PHONE_CAPTIONS = SettingsSnapshotMapper.KEY_SLOW_PHONE_CAPTIONS
        private const val KEY_CAPTION_SPEED = SettingsSnapshotMapper.KEY_CAPTION_SPEED
        private const val KEY_CAPTION_SPEED_KEY = SettingsSnapshotMapper.KEY_CAPTION_SPEED_KEY
        private const val KEY_CAPTION_CALLS_BEHIND = SettingsSnapshotMapper.KEY_CAPTION_CALLS_BEHIND
        private const val KEY_TRANSCRIPT_TAP = SettingsSnapshotMapper.KEY_TRANSCRIPT_TAP
        private const val KEY_SMS_SAVED_SENDERS_ONLY = SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY
        private const val KEY_FSI_EXPLAINER_DISMISSED = SettingsSnapshotMapper.KEY_FSI_EXPLAINER_DISMISSED
        private const val KEY_DEBUG_EVENT_STREAM = SettingsSnapshotMapper.KEY_DEBUG_EVENT_STREAM
        private const val KEY_CONTACTS_RECENTS_GROUP_REPEAT_CALLS = SettingsSnapshotMapper.KEY_CONTACTS_RECENTS_GROUP_REPEAT_CALLS
        private const val KEY_SIP_ENGINE_CHOICE = SettingsSnapshotMapper.KEY_SIP_ENGINE_CHOICE
        private const val KEY_PUSH_UP_TOKEN = "push_up_token"
        private const val KEY_PUSH_SWITCH_PENDING = "push_switch_pending"
        private const val KEY_EMBEDDED_TS_RESTORED_SIGNIN_PENDING = "embedded_ts_restored_signin_pending"
        /** Not exported and kept across a restore: they describe this install, not the user's choices. */
        private val DEVICE_ONLY_KEYS = setOf(
            // Agreed on this phone: a backup must not carry it to another one.
            // The speed keys are only left behind by older versions.
            KEY_SLOW_PHONE_CAPTIONS,
            KEY_CAPTION_SPEED,
            KEY_CAPTION_SPEED_KEY,
            KEY_CAPTION_CALLS_BEHIND,
            KEY_PUSH_UP_TOKEN,
            KEY_PUSH_SWITCH_PENDING,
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
            key in DEVICE_ONLY_KEYS || key.startsWith("$KEY_PUSH_UP_TOKEN:") || key.startsWith("push_up_token_adopted:")
    }
}
