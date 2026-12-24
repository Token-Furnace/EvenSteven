package org.evensteven.phone.data

import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.CaptionsEngine
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val forceEmergencyViaSim: Boolean = true,
    val emergencyNoSimLine: CallLineId? = null,
    val emergencyLineFailLine: CallLineId? = null,
    val emergencyAllowUnencrypted: Boolean = true,
    val emergencyAllowPathSkip: Boolean = true,
    val listTapBehavior: ListTapBehavior = ListTapBehavior.SMART_REMEMBER,
    val dialpadCallButtonMode: DialpadCallButtonMode = DialpadCallButtonMode.SELECTED_LINE,
    val dialpadSkin: DialpadSkin = DialpadSkin.MATERIAL_PILLS,
    val openDialpadOnStart: Boolean = false,
    val audioCodecPreferences: List<AudioCodecPreference> = emptyList(),
    val selectedLineId: CallLineId? = null,
    val hasEverSelectedLine: Boolean = false,
    // Sender last picked or used in the new-message composer (#820): a SIP
    // account id or "carrier:<subId>". Null until the first selection.
    // Separate from selectedLineId, which is the line for calls.
    val lastMessageSenderId: String? = null,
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
    val pushWakeChoice: PushWakeChoice = PushWakeChoice.ALWAYS_ON,
    // Persisted opt-in for local call recording. Defaults off; a per-call
    // explicit tap consent is still required before anything is recorded.
    val recordingConsentEnabled: Boolean = false,
    // Live captions toggle (#834). Defaults off; mirrors recordingConsentEnabled.
    val captionsEnabled: Boolean = false,
    // User-selected captions engine (#834); AUTO resolves by availability.
    val captionsEngine: CaptionsEngine = CaptionsEngine.AUTO,
    // What to do when this phone cannot caption both sides live (#834).
    val slowPhoneCaptions: SlowPhoneCaptions = SlowPhoneCaptions.ASK,
    // Last speed check and the opaque engine/version it was made with (#834).
    val captionSpeed: CaptionSpeed = CaptionSpeed.UNKNOWN,
    val captionSpeedKey: String? = null,
    // Calls with that engine in which captions fell behind, see CaptionSpeeds.
    val captionCallsBehind: Int = 0,
    // Persisted inbound-alert preference (#39): false (default) alerts
    // for every completed inbound message; true alerts only for resolved
    // saved contacts. Pure/proof layer only — no release runtime consumer
    // reads this yet.
    val smsSavedSendersOnly: Boolean = false,
    // Raw stored SIP engine choice; null = absent. Preserved verbatim
    // (unknown values included) — never mapped to an enum/default here.
    val sipEngineChoiceRaw: String? = null,
    // Local call-screening policy (#36). Defaults are fail-open: disabled and
    // no rules unless explicitly enabled.
    val screeningEnabled: Boolean = false,
    val screeningActions: ScreeningActions = ScreeningActions(),
    val screeningForeignPrefixes: Set<String> = emptySet(),
    val screeningExplicitDeny: Set<String> = emptySet(),
    val screeningExplicitAllow: Set<String> = emptySet(),
    val screeningAllowedCountries: Set<String> = emptySet(),
    val screeningScamCodeExceptions: Set<String> = emptySet(),
    // Local SMS screening policy (#448). Defaults are fail-open: disabled and
    // no rules unless explicitly enabled. Persisted through the separate
    // evensteven_sms_screening prefs file via SmsScreeningConfigCodec; the
    // explicit deny/allow lists are shared with call screening at read time
    // (withSharedCallScreeningLists), so no SMS-side list fields are edited
    // by the SMS settings UI.
    val smsScreeningEnabled: Boolean = false,
    val smsScreeningRejectUnknown: Boolean = false,
    val smsScreeningRejectWithheld: Boolean = false,
    val smsScreeningForeignPrefixes: Set<String> = emptySet(),
    val smsScreeningExplicitDeny: Set<String> = emptySet(),
    val smsScreeningExplicitAllow: Set<String> = emptySet(),
    val smsScreeningKeywordRules: Set<String> = emptySet(),
    // One-time dismissal of the settings-only full-screen-intent explainer.
    val fsiExplainerDismissed: Boolean = false,
    // NPU-transcript spike toggle: per-direction call-audio tap switch, default off.
    val transcriptTapEnabled: Boolean = false,
    // #489/#624 event-stream master switch: OFF by default, single runtime
    // source of truth in every build (one app, one build); the stream emits
    // nothing until turned on.
    val debugEventStreamEnabled: Boolean = false,
    // Nemotron speed-check verdict stored beside captionSpeed (#834, Task A):
    // true when even one side alone was too slow. Appended at the end so
    // positional constructions above keep their meaning.
    val captionOneSideTooSlow: Boolean = false,
) {
}
