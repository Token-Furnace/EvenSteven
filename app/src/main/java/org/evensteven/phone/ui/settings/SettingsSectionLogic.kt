package org.evensteven.phone.ui.settings

import org.evensteven.phone.data.SimStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.network.EmbeddedTailscaleState
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.model.AudioOnlyProviderPolicy
import org.evensteven.phone.sip.EngineSelection
import org.evensteven.phone.sip.SipEndReason
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.VideoCapability
import org.evensteven.phone.sip.VideoCapabilityPolicy
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingTone

/**
 * Pure, Compose-free derivations extracted from `LinesAndSettingsSheet.kt`.
 *
 * This file deliberately has no Android or Compose imports. The Compose layer maps the
 * enums returned here to `stringResource(...)` calls and to colors. Literal strings that
 * were hard-coded in the original UI ("SIM n", "tsnet", "Tailnet", "100.x", "error",
 * "ntfy"/"UnifiedPush" prefixes) are preserved exactly.
 *
 * Inputs are narrow primitives or JVM-safe model enums; no editor/panel state bag and
 * no `SipAccount`/`SimLineDescriptor` construction happens here.
 */

// ---------------------------------------------------------------------------------------------
// SIM
// ---------------------------------------------------------------------------------------------

/** Why the SIM section shows an empty-state message. Mapped to string resources by Compose. */
enum class SimEmptyReason {
    PERMISSION_REQUIRED,
    DISCOVERY_UNAVAILABLE,
    NONE_DETECTED
}

/**
 * Exact subtitle built under each SIM card title:
 * system label (only when non-blank and different from the effective label),
 * then phone number (only when non-blank), then `SIM <slotIndex + 1>` (only when
 * `slotIndex >= 0`), joined with the display separator.
 */
fun simSubtitle(
    effectiveLabel: String,
    systemLabel: String,
    phoneNumber: String,
    slotIndex: Int,
    separator: String = " • "
): String = buildList {
    if (systemLabel.isNotBlank() && systemLabel != effectiveLabel) {
        add(systemLabel)
    }
    if (phoneNumber.isNotBlank()) add(phoneNumber)
    if (slotIndex >= 0) add("SIM ${slotIndex + 1}")
}.joinToString(separator)

/** Exact empty-state mapping: RESTRICTED / UNAVAILABLE / anything else. */
fun simEmptyReason(status: SimStatus): SimEmptyReason = when (status) {
    SimStatus.RESTRICTED -> SimEmptyReason.PERMISSION_REQUIRED
    SimStatus.UNAVAILABLE -> SimEmptyReason.DISCOVERY_UNAVAILABLE
    else -> SimEmptyReason.NONE_DETECTED
}

/** Only a failed SIM read with Android's restricted result is evidence of role denial. */
enum class SimRoleReadFailure { NONE, DEFAULT_DIALER_REQUIRED, ANDROID_REFUSED }

fun simRoleReadFailure(
    hasLines: Boolean,
    androidRefusedRead: Boolean,
    isDefaultDialer: Boolean
): SimRoleReadFailure = when {
    hasLines || !androidRefusedRead -> SimRoleReadFailure.NONE
    isDefaultDialer -> SimRoleReadFailure.ANDROID_REFUSED
    else -> SimRoleReadFailure.DEFAULT_DIALER_REQUIRED
}

// ---------------------------------------------------------------------------------------------
// SIP account card
// ---------------------------------------------------------------------------------------------

/** Dot color tone for a SIP account card. Mapped to Compose colors by the UI layer. */
enum class SipDotTone {
    REGISTERED,
    REGISTERING,
    ERROR,
    UNREGISTERED,

    /** Account switch is off (issue #546): no registration is attempted, so no Online/Offline claim. */
    DISABLED
}

/**
 * [state] may be null when there is no status for the account; null means UNREGISTERED.
 * A disabled account ([enabled] false, issue #546) is always [SipDotTone.DISABLED]: the
 * engine never registers it, so a missing status must not read as a registration failure.
 */
fun sipDotTone(state: RegistrationState?, enabled: Boolean = true): SipDotTone {
    if (!enabled) return SipDotTone.DISABLED
    return when (state) {
        RegistrationState.REGISTERED -> SipDotTone.REGISTERED
        RegistrationState.REGISTERING -> SipDotTone.REGISTERING
        RegistrationState.ERROR -> SipDotTone.ERROR
        RegistrationState.UNREGISTERED, null -> SipDotTone.UNREGISTERED
    }
}

/**
 * Tailnet badge text: `"tsnet"` when the embedded (tsnet) mode is used, else `"Tailnet"`
 * when [isTailnetDomain] is true, else null (no badge).
 *
 * [isTailnetDomain] is caller-supplied so this file never calls
 * `TailscaleMonitor.isTailscaleAddress` (that class holds an Android `Context`); the
 * Compose layer computes it from the account domain exactly as before.
 *
 * A disabled account ([enabled] false, issue #546) shows no badge: config badges
 * describe how the line would connect, not that it is active.
 */
fun sipTailnetBadge(
    useEmbeddedTailscale: Boolean,
    isTailnetDomain: Boolean,
    enabled: Boolean = true
): String? = when {
    !enabled -> null
    useEmbeddedTailscale -> "tsnet"
    isTailnetDomain -> "Tailnet"
    else -> null
}

/**
 * Encryption badge text: `shortLabel` for any encryption except [SipMediaEncryption.NONE];
 * null while the account is disabled (issue #546).
 */
fun sipEncryptionBadge(encryption: SipMediaEncryption, enabled: Boolean = true): String? =
    if (!enabled || encryption == SipMediaEncryption.NONE) null else encryption.shortLabel

// ---------------------------------------------------------------------------------------------
// Audio codecs
// ---------------------------------------------------------------------------------------------

/** Pure moveUp: returns a new list with the item at [index] swapped up, or [codecs] unchanged at the top/out of bounds. Never mutates [codecs]. */
fun moveAudioCodecUp(codecs: List<AudioCodecInfo>, index: Int): List<AudioCodecInfo> {
    if (index !in 1..codecs.lastIndex) return codecs
    val result = codecs.toMutableList()
    val item = result.removeAt(index)
    result.add(index - 1, item)
    return result
}

/** Pure moveDown: returns a new list with the item at [index] swapped down, or [codecs] unchanged at the bottom/out of bounds. Never mutates [codecs]. */
fun moveAudioCodecDown(codecs: List<AudioCodecInfo>, index: Int): List<AudioCodecInfo> {
    if (index !in 0 until codecs.lastIndex) return codecs
    val result = codecs.toMutableList()
    val item = result.removeAt(index)
    result.add(index + 1, item)
    return result
}

/**
 * Toggle guard, exactly as the codec dialog switch behaved: a mandatory fallback codec
 * can never be toggled, and disabling is rejected when it would leave no enabled codec
 * ([enabledCount] is the count of currently enabled codecs in the list).
 */
fun isAudioCodecToggleAllowed(
    isMandatoryFallback: Boolean,
    enabledCount: Int,
    checked: Boolean
): Boolean {
    if (isMandatoryFallback) return false
    if (!checked && enabledCount <= 1) return false
    return true
}

/**
 * Returns a new list with the codec at [index] set to [checked], or [codecs] unchanged
 * when the index is out of bounds or [isAudioCodecToggleAllowed] rejects the change.
 */
fun toggleAudioCodecAt(
    codecs: List<AudioCodecInfo>,
    index: Int,
    checked: Boolean
): List<AudioCodecInfo> {
    if (index !in codecs.indices) return codecs
    val codec = codecs[index]
    if (!isAudioCodecToggleAllowed(codec.isMandatoryFallback, codecs.count { it.enabled }, checked)) {
        return codecs
    }
    val result = codecs.toMutableList()
    result[index] = codec.copy(enabled = checked)
    return result
}

/** Save mapping for one codec: mandatory fallbacks are always saved as enabled. */
fun audioCodecPreferenceForSave(codec: AudioCodecInfo): AudioCodecPreference =
    AudioCodecPreference(key = codec.key, enabled = codec.enabled || codec.isMandatoryFallback)

/** Save mapping for the whole dialog list, preserving order. */
fun audioCodecPreferencesForSave(codecs: List<AudioCodecInfo>): List<AudioCodecPreference> =
    codecs.map { audioCodecPreferenceForSave(it) }

// ---------------------------------------------------------------------------------------------
// SIP account editor
// ---------------------------------------------------------------------------------------------

/**
 * Result tuple of applying a provider preset in the editor dropdown, exactly as the
 * original `onClick` assigned the editor fields:
 * [domain] keeps the current domain when the preset has no default domain,
 * [displayName] is only replaced when the current display name is blank and the
 * preset is not [ProviderPreset.CUSTOM].
 */
data class SipPresetApplication(
    val preset: ProviderPreset,
    val domain: String,
    val portText: String,
    val transport: SipTransport,
    val useEmbeddedTailscale: Boolean,
    val displayName: String,
    // Issue #750 Part B: video default for a NEW account under this preset,
    // from the effective domain's catalogue capability (see
    // defaultVideoEnabledForNewAccount).
    val videoEnabledDefault: Boolean
)

/** Applies [preset] to the current editor [currentDomain]/[currentDisplayName] values. */
fun applySipPreset(
    preset: ProviderPreset,
    currentDomain: String,
    currentDisplayName: String
): SipPresetApplication {
    val effectiveDomain = if (preset.defaultDomain.isNotEmpty()) preset.defaultDomain else currentDomain
    return SipPresetApplication(
        preset = preset,
        domain = effectiveDomain,
        portText = preset.defaultPort.toString(),
        transport = preset.defaultTransport,
        useEmbeddedTailscale = preset == ProviderPreset.TAILSCALE_PBX,
        displayName = if (currentDisplayName.isBlank() && preset != ProviderPreset.CUSTOM) {
            preset.brandName
        } else {
            currentDisplayName
        },
        videoEnabledDefault = defaultVideoEnabledForNewAccount(
            VideoCapabilityPolicy.videoCapability(effectiveDomain)
        )
    )
}

/**
 * Issue #1374 app-side pin of the core-model domain rule: default transport
 * for a NEW account by domain (sip2sip.info -> TLS, everything else UDP).
 * Delegates to [org.evensteven.phone.model.defaultTransportForNewAccountDomain];
 * provider presets keep their own [ProviderPreset.defaultTransport].
 */
fun defaultTransportForNewAccountDomain(domain: String): SipTransport =
    org.evensteven.phone.model.defaultTransportForNewAccountDomain(domain)

/**
 * Issue #1374 editor-facing rule while typing the SIP account editor's domain
 * field: the domain default applies ONLY to a new account (`existing == null`)
 * and only while the user has not picked a transport themselves
 * ([transportPicked]); an explicit pick keeps their choice on later
 * keystrokes, and an existing account keeps its stored [current] untouched.
 * Returns the transport to adopt, or [current] unchanged when the rule does
 * not apply.
 */
fun transportAfterDomainTyping(
    existing: SipAccount?,
    domain: String,
    transportPicked: Boolean,
    current: SipTransport?
): SipTransport? =
    if (existing == null && !transportPicked) {
        defaultTransportForNewAccountDomain(domain)
    } else {
        current
    }

/**
 * Issue #1374: port text to adopt when typing the domain field changed the
 * new-account transport ([previousTransport] != [newTransport]). The transport
 * chip path keeps the port in step with [portTextAfterTransportSwitch]; the
 * domain-typing path must do the same only when the transport actually
 * changes, and must keep port texts that are not exactly "5060"/"5061"
 * verbatim ([portTextAfterTransportSwitch] already does that). With no
 * transport change (or an explicit pick / existing account, where the rule
 * does not apply) the port text is returned untouched.
 */
fun portAfterDomainTyping(
    currentPortText: String,
    previousTransport: SipTransport?,
    newTransport: SipTransport
): String =
    if (previousTransport != null && previousTransport != newTransport) {
        portTextAfterTransportSwitch(currentPortText, newTransport)
    } else {
        currentPortText
    }

/** Issue #1374: transport and port text after one domain-field keystroke. */
data class DomainTypingResult(
    val transport: SipTransport?,
    val portText: String
)

/**
 * Issue #1374: outcome of one keystroke in the SIP account editor's domain
 * field. The transport follows [transportAfterDomainTyping]; when the
 * transport actually changed from a non-null previous transport, the port
 * text follows [portAfterDomainTyping] exactly like the transport-chip path.
 * Existing accounts and explicit picks keep transport and port untouched.
 */
fun domainTypingResult(
    existing: SipAccount?,
    domain: String,
    transportPicked: Boolean,
    currentTransport: SipTransport?,
    currentPortText: String
): DomainTypingResult {
    val nextTransport = transportAfterDomainTyping(existing, domain, transportPicked, currentTransport)
    val portText =
        if (nextTransport != currentTransport && nextTransport != null && currentTransport != null) {
            portAfterDomainTyping(currentPortText, currentTransport, nextTransport)
        } else {
            currentPortText
        }
    return DomainTypingResult(
        transport = nextTransport ?: currentTransport,
        portText = portText
    )
}

/**
 * Issue #750 Part B: editor presentation of the per-account video control.
 * [savedVideoEnabled] is what Save writes before any user toggle (the
 * editor's form state starts at [checkboxChecked]).
 */
data class SipVideoControlPresentation(
    val showCheckbox: Boolean,
    val showInfoButton: Boolean,
    val checkboxChecked: Boolean,
    val savedVideoEnabled: Boolean
)

/** New-account video default by catalogue capability: SUPPORTED on, else off. */
fun defaultVideoEnabledForNewAccount(capability: VideoCapability): Boolean =
    capability == VideoCapability.SUPPORTED

/**
 * Editor rule for the video control (issue #750 Part B):
 * - UNSUPPORTED (new or existing, any stored value): info button only, no
 *   checkbox, Save always writes false;
 * - otherwise checkbox shown: new accounts start at
 *   [defaultVideoEnabledForNewAccount], existing accounts keep stored.
 */
fun sipVideoControlPresentation(
    capability: VideoCapability,
    isNewAccount: Boolean,
    storedVideoEnabled: Boolean
): SipVideoControlPresentation {
    if (capability == VideoCapability.UNSUPPORTED) {
        return SipVideoControlPresentation(
            showCheckbox = false,
            showInfoButton = true,
            checkboxChecked = false,
            savedVideoEnabled = false
        )
    }
    val initial = if (isNewAccount) {
        defaultVideoEnabledForNewAccount(capability)
    } else {
        storedVideoEnabled
    }
    return SipVideoControlPresentation(
        showCheckbox = true,
        showInfoButton = false,
        checkboxChecked = initial,
        savedVideoEnabled = initial
    )
}

/**
 * Display name for a known video-unsupported provider domain, or null when
 * the domain is not a recorded audio-only provider. The classifier is the
 * single [AudioOnlyProviderPolicy] rule shared with persistence/engines.
 */
fun unsupportedVideoProviderName(domain: String?): String? =
    if (AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(domain)) "VoIP.ms" else null

/**
 * The recorded provider answer shown in the "Why no video?" sheet: the
 * engine-neutral SIP display form of the 488 media rejection.
 */
fun recordedVideoRejectionAnswer(): String =
    SipEndReason(code = 488, phrase = "Not Acceptable Here", server = null, raw = "").display

/** Digits-only filter applied to every port text-field change. */
fun filterPortInput(input: String): String = input.filter { ch -> ch in '0'..'9' }

/** Parses [portText], coerced into 1..65535, falling back to [fallbackPort] when unparsable. */
fun parsePort(portText: String, fallbackPort: Int): Int =
    portText.toIntOrNull()?.coerceIn(1, 65535) ?: fallbackPort

/** Parses [portText], falling back to [transport]'s default port when unparsable. */
fun parsePort(portText: String, transport: SipTransport): Int =
    parsePort(portText, transport.defaultPort)

/**
 * Port text after a transport switch: replaced with the new transport's default port
 * only when the current text is exactly `"5060"` or `"5061"`; otherwise kept verbatim.
 */
fun portTextAfterTransportSwitch(currentPortText: String, newTransportDefaultPort: Int): String =
    if (currentPortText == "5060" || currentPortText == "5061") {
        newTransportDefaultPort.toString()
    } else {
        currentPortText
    }

/** [portTextAfterTransportSwitch] using [newTransport]'s default port. */
fun portTextAfterTransportSwitch(currentPortText: String, newTransport: SipTransport): String =
    portTextAfterTransportSwitch(currentPortText, newTransport.defaultPort)

/** Selecting [SipMediaEncryption.NONE] clears the mandatory flag; any other selection keeps it. */
fun mediaEncryptionMandatoryAfterSelection(
    selected: SipMediaEncryption,
    currentMandatory: Boolean
): Boolean = if (selected == SipMediaEncryption.NONE) false else currentMandatory

/** Effective mandatory flag at save time: mandatory only counts when encryption is not NONE. */
fun effectiveMediaEncryptionMandatory(
    mandatory: Boolean,
    encryption: SipMediaEncryption
): Boolean = mandatory && encryption != SipMediaEncryption.NONE

/** Effective display name at save time: trimmed display name, or the trimmed domain when blank. */
fun effectiveSipDisplayName(displayName: String, domain: String): String =
    displayName.trim().ifBlank { domain.trim() }

/**
 * Caller ID name validity (issue #516): empty is valid (no display name
 * sent); otherwise at most [CALLER_ID_NAME_MAX_LENGTH] characters and every
 * char must be printable ASCII (0x20..0x7E) excluding '"' and '\' (header-breaking).
 * Non-ASCII is rejected. Deliberately conservative vs sanitizeCallerIdName
 * (length counted pre-trim): the editor rejects a few inputs the sanitizer
 * would repair, which is safe — stored values are always valid.
 */
fun isValidCallerIdName(raw: String): Boolean =
    raw.length <= org.evensteven.phone.model.CALLER_ID_NAME_MAX_LENGTH &&
        raw.all { it.code in 0x20..0x7E && it != '"' && it != '\\' }

internal fun sipServerForSave(input: String): String = input.trim().replace(" ", "")

internal fun SipAccount.withSipLogin(username: String, password: String, server: String): SipAccount =
    copy(username = username, password = password, domain = sipServerForSave(server))

/** The editor's Save button is enabled only when both username and domain are non-blank. */
fun isValidSipAccountForm(username: String, domain: String): Boolean =
    username.isNotBlank() && domain.isNotBlank()

/** Editor switch for the required SOCKS5 signaling proxy (issue #51 surface, #52 dialer). */
fun signalingProxyTypeForSave(enabled: Boolean): SignalingProxyType =
    if (enabled) SignalingProxyType.SOCKS5 else SignalingProxyType.NONE

/** Port text shown in the editor for a stored nullable signaling-proxy port. */
fun signalingProxyPortText(port: Int?): String = port?.toString().orEmpty()

/**
 * Parses the signaling-proxy port text at save time: blank is null (the route
 * resolver then defaults to 1080 or an embedded host port). Digits are kept
 * verbatim, even out of range, so the engine route refusal names
 * `signalingProxyPort` instead of the editor silently clamping the value.
 * Text that overflows Int parses to null; the editor field filters digits only.
 */
fun parseSignalingProxyPort(portText: String): Int? = portText.trim().toIntOrNull()

/** True while the media-relay policy needs the TURN endpoint fields shown. */
fun showsTurnRelayFields(policy: MediaRelayPolicy): Boolean =
    policy == MediaRelayPolicy.RELAY_ONLY

/** Port text shown in the editor for a stored nullable TURN relay port. */
fun turnRelayPortText(port: Int?): String = port?.toString().orEmpty()

/**
 * Parses the TURN relay port text at save time: blank is null (the engine
 * resolver then uses an embedded port or `MediaRelayGuard.DEFAULT_TURN_PORT`).
 * Digits are kept verbatim, even out of range, so the engine refusal names
 * `turnRelayPort` instead of the editor silently clamping the value. Text that
 * overflows Int parses to null; the editor field filters digits only.
 */
fun parseTurnRelayPort(portText: String): Int? = portText.trim().toIntOrNull()

/**
 * Save mapping for the media-relay policy. Deliberately verbatim: the editor
 * never downgrades a policy. `RELAY_ONLY` without a valid TURN endpoint is
 * refused fail-closed by the engines, never silently turned into direct media.
 */
fun mediaRelayPolicyForSave(selected: MediaRelayPolicy): MediaRelayPolicy = selected

/**
 * Gate for a contributor-owned setting (SOCKS5 proxy #52, TURN relay #53,
 * contributor issue #1634).
 *
 * [stored] is the account's persisted value (the "off" value for a new line).
 * Allowed: select [off], or go back to [stored] before Save. Any other choice
 * is blocked so the caller can show the contributor popup and leave the
 * setting unchanged.
 */
fun <T> contributorSettingChangeAllowed(stored: T, requested: T, off: T): Boolean =
    requested == off || requested == stored

// ---------------------------------------------------------------------------------------------
// Push
// ---------------------------------------------------------------------------------------------

/**
 * Endpoint preview in the push config dialog: the configured UnifiedPush endpoint for
 * [PushMode.UNIFIED_PUSH], or the built direct-ntfy endpoint for [PushMode.DIRECT_NTFY].
 */
fun pushPreviewEndpoint(
    mode: PushMode,
    unifiedPushEndpoint: String,
    ntfyServer: String,
    ntfyTopic: String
): String = when (mode) {
    PushMode.UNIFIED_PUSH -> unifiedPushEndpoint
    PushMode.DIRECT_NTFY -> PushConfigHelper.buildDirectNtfyEndpoint(ntfyServer, ntfyTopic)
}

/** Kind of push-card subtitle. DISABLED/ACTIVE map to string resources in Compose. */
enum class PushSubtitleKind {
    DISABLED,
    DETAIL,
    ACTIVE
}

/**
 * Push-card subtitle derivation. For [PushSubtitleKind.DETAIL], [detailText] is the
 * complete hard-coded text from the original UI: `"ntfy • <detail>"` in direct-ntfy
 * mode, `"UnifiedPush • <detail>"` otherwise. It is null for DISABLED/ACTIVE.
 */
data class PushSubtitleText(
    val kind: PushSubtitleKind,
    val detailText: String? = null
)

/** Exact subtitle selection: disabled wins, then a non-blank status detail, then active. */
fun pushSubtitleText(
    pushEnabled: Boolean,
    pushMode: PushMode,
    statusDetail: String
): PushSubtitleText = when {
    !pushEnabled -> PushSubtitleText(PushSubtitleKind.DISABLED)
    statusDetail.isNotBlank() -> PushSubtitleText(
        kind = PushSubtitleKind.DETAIL,
        detailText = "${if (pushMode == PushMode.DIRECT_NTFY) "ntfy" else "UnifiedPush"} • $statusDetail"
    )
    else -> PushSubtitleText(PushSubtitleKind.ACTIVE)
}

// ---------------------------------------------------------------------------------------------
// Embedded (tsnet) Tailscale card
// ---------------------------------------------------------------------------------------------

/**
 * Kind of embedded-Tailscale status text. Mapped to string resources by Compose:
 * CONNECTED -> ts_embedded_connected, STARTING -> ts_embedded_starting,
 * NEEDS_LOGIN -> ts_embedded_needs_login, ERROR -> ts_embedded_error,
 * OFF_SYSTEM_VPN -> ts_embedded_off_system_vpn, OFF -> access_state_off,
 * STOPPED_SUBTITLE -> ts_embedded_subtitle.
 */
enum class EmbeddedTailscaleStatusTextKind {
    CONNECTED,
    STARTING,
    NEEDS_LOGIN,
    /** NEEDS_LOGIN right after a backup restore brought the sign-in back (#783): say so plainly. */
    NEEDS_LOGIN_RESTORED,
    ERROR,
    OFF_SYSTEM_VPN,
    OFF,
    STOPPED_SUBTITLE
}

data class EmbeddedTailscaleStatusText(
    val kind: EmbeddedTailscaleStatusTextKind,
    val argument: String? = null
)

/**
 * Embedded-Tailscale status text derivation. [argument] is the single resource
 * placeholder for CONNECTED (embedded IP, falling back to `"100.x"` when blank)
 * and ERROR (detail, falling back to `"error"` when blank); it is null for
 * STARTING/NEEDS_LOGIN/OFF_SYSTEM_VPN/OFF/STOPPED_SUBTITLE.
 *
 * Issue #751: when [embeddedEnabled] is false the derived status is OFF (or
 * OFF_SYSTEM_VPN when a system VPN is present), never CONNECTED. [systemVpnAddress]
 * is intentionally accepted but never placed in [EmbeddedTailscaleStatusText]:
 * the system Tailscale VPN address (100.103.x) must never surface as the
 * built-in node's address. With the embedded node enabled, CONNECTED carries
 * only [embeddedTailscaleIp].
 */
@Suppress("UNUSED_PARAMETER")
fun embeddedTailscaleStatusText(
    embeddedEnabled: Boolean,
    state: EmbeddedTailscaleState,
    embeddedTailscaleIp: String,
    embeddedDetail: String,
    systemVpnPresent: Boolean,
    systemVpnAddress: String?,
    /** A restored node sign-in is pending (issue #783): NEEDS_LOGIN then means it stopped being valid. */
    restoredSignInInvalid: Boolean = false
): EmbeddedTailscaleStatusText {
    if (!embeddedEnabled) {
        return if (systemVpnPresent) {
            EmbeddedTailscaleStatusText(kind = EmbeddedTailscaleStatusTextKind.OFF_SYSTEM_VPN)
        } else {
            EmbeddedTailscaleStatusText(kind = EmbeddedTailscaleStatusTextKind.OFF)
        }
    }
    return when (state) {
        EmbeddedTailscaleState.RUNNING -> EmbeddedTailscaleStatusText(
            kind = EmbeddedTailscaleStatusTextKind.CONNECTED,
            argument = embeddedTailscaleIp.ifBlank { "100.x" }
        )
        EmbeddedTailscaleState.STARTING -> EmbeddedTailscaleStatusText(
            kind = EmbeddedTailscaleStatusTextKind.STARTING
        )
        EmbeddedTailscaleState.NEEDS_LOGIN -> EmbeddedTailscaleStatusText(
            kind = if (restoredSignInInvalid) {
                EmbeddedTailscaleStatusTextKind.NEEDS_LOGIN_RESTORED
            } else {
                EmbeddedTailscaleStatusTextKind.NEEDS_LOGIN
            }
        )
        EmbeddedTailscaleState.ERROR -> EmbeddedTailscaleStatusText(
            kind = EmbeddedTailscaleStatusTextKind.ERROR,
            argument = embeddedDetail.ifBlank { "error" }
        )
        EmbeddedTailscaleState.STOPPED -> EmbeddedTailscaleStatusText(
            kind = EmbeddedTailscaleStatusTextKind.STOPPED_SUBTITLE
        )
    }
}

// ---------------------------------------------------------------------------------------------
// SIP engine choice (issue #47)
// ---------------------------------------------------------------------------------------------

/**
 * Display label for a SIP engine kind. Product names are proper nouns and are
 * not translated; deriving from the canonical enum through the existing log
 * token keeps the UI label in sync with [SipEngineKind] without new strings.
 */
fun sipEngineLabel(kind: SipEngineKind): String =
    EngineSelection.logToken(kind).replaceFirstChar { it.uppercaseChar() }

/**
 * Effective kind when neither a persisted choice nor a running engine says
 * otherwise: the bundled default [EngineSelection.currentKind] — the same
 * single constant the factory registry uses as its absent default — gated by
 * the same availability rule [EngineSelection.resolve] applies to an absent
 * choice (the default is selected only while this build can construct it).
 * Null when that default is not constructible here: no row is selected.
 */
fun sipEngineDefaultKind(available: Set<SipEngineKind>): SipEngineKind? =
    EngineSelection.currentKind.takeIf { it in available }

// ---------------------------------------------------------------------------------------------
// Per-account ring settings (#844)
// ---------------------------------------------------------------------------------------------

/** #844: what a line card's ring summary says. Mapped to string resources by Compose. */
enum class RingSummaryKind {
    DEFAULT,
    TONE,
    CUSTOM,
    CUSTOM_MISSING,
    SILENT,
    VIBRATE_ONLY
}

/**
 * #844: one line card's ring summary. [extraVibrate] is vibration on top of a
 * tone; silent and vibrate-only summaries already say it themselves.
 */
data class RingSummaryState(val kind: RingSummaryKind, val extraVibrate: Boolean)

/**
 * #844: maps an account's stored ring settings (plus whether its custom tone
 * file still exists) to what the card summary shows. A vanished custom file is
 * reported as [RingSummaryKind.CUSTOM_MISSING]: the ring resolver falls back to
 * the system default at call time, so the card must not claim a working custom
 * tone. Silent/vibrate-only win over the tone choice exactly like
 * [org.evensteven.phone.ui.ring.RingPolicy] does (silent + vibrate is vibration
 * alone, same as vibrate-only).
 */
fun ringSummaryState(settings: AccountRingSettings, customFileExists: Boolean): RingSummaryState {
    val kind = when {
        // Vibrate-only and silent+vibrate both end as vibration alone
        // (RingPolicy: wantsVibrate = vibrateOnly || vibrate), so the card
        // says the outcome instead of two different words for the same ring.
        settings.vibrateOnly || (settings.silent && settings.vibrate) -> RingSummaryKind.VIBRATE_ONLY
        settings.silent -> RingSummaryKind.SILENT
        settings.tone is RingTone.Custom ->
            if (customFileExists) RingSummaryKind.CUSTOM else RingSummaryKind.CUSTOM_MISSING
        settings.tone is RingTone.Preinstalled -> RingSummaryKind.TONE
        else -> RingSummaryKind.DEFAULT
    }
    val extraVibrate = settings.vibrate &&
        kind != RingSummaryKind.SILENT && kind != RingSummaryKind.VIBRATE_ONLY
    return RingSummaryState(kind, extraVibrate)
}

/** #844: the three switches of the ring editor. */
enum class RingToggle { SILENT, VIBRATE, VIBRATE_ONLY }

/** #844: editable switch state of the ring editor. */
data class RingToggleState(
    val silent: Boolean,
    val vibrate: Boolean,
    val vibrateOnly: Boolean
) {
    /** #844: the settings to persist for [tone] with the current switches. */
    fun toSettings(tone: RingTone): AccountRingSettings =
        AccountRingSettings(tone = tone, silent = silent, vibrate = vibrate, vibrateOnly = vibrateOnly)

    companion object {
        fun of(settings: AccountRingSettings): RingToggleState =
            RingToggleState(settings.silent, settings.vibrate, settings.vibrateOnly)
    }
}

/**
 * #844: applies one switch change. Silent and vibrate-only are mutually
 * exclusive (the resolver gives vibrate-only precedence, but the editor never
 * shows both on). Vibration is not copied into [RingToggleState.vibrate] when
 * vibrate-only turns on: the resolver already forces vibration then, so turning
 * vibrate-only off restores the user's own vibrate choice.
 */
fun RingToggleState.withToggle(toggle: RingToggle, on: Boolean): RingToggleState = when (toggle) {
    RingToggle.SILENT -> copy(silent = on, vibrateOnly = if (on) false else vibrateOnly)
    RingToggle.VIBRATE -> copy(vibrate = on)
    RingToggle.VIBRATE_ONLY -> copy(vibrateOnly = on, silent = if (on) false else silent)
}
