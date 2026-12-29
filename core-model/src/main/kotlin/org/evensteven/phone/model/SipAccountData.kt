package org.evensteven.phone.model

import java.util.UUID

data class SipAccount(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String,
    // Per-account Caller ID name (issue #516): the SIP From display name,
    // independent of the line label above. Empty = no display name sent
    // (carrier/CNAM decides). The number itself always comes from the
    // provider. Sanitized on save/read via sanitizeCallerIdName.
    val callerIdName: String = "",
    val username: String,
    val authUsername: String = "",
    val password: String,
    val domain: String,
    val port: Int = 5060,
    val outboundProxy: String = "",
    // Required network SOCKS5 signaling proxy (issue #52), separate from the
    // SIP outboundProxy above. Defaults preserve existing behavior. The
    // password rides the same encrypted accounts blob as the SIP password
    // (SipAccountRepository); it never enters the signaling descriptor.
    val signalingProxyType: SignalingProxyType = SignalingProxyType.NONE,
    val signalingProxyHost: String = "",
    val signalingProxyPort: Int? = null,
    val signalingProxyUsername: String = "",
    val signalingProxyPassword: String = "",
    val signalingProxyAuthRequired: Boolean = false,
    // When true, wrap the connection to the SOCKS5 proxy in verified TLS
    // (e.g. SOCKS5-over-TLS on TCP 443) before the RFC 1929 handshake.
    val signalingProxyTls: Boolean = false,
    // Required media-relay policy (issue #53), separate from the signaling
    // proxy fields above. Defaults preserve existing behavior; RELAY_ONLY
    // is satisfied via the SOCKS5+TURN network plugin when paired with
    // SOCKS5 + a valid TURN endpoint, and refused fail-closed otherwise.
    val mediaRelayPolicy: MediaRelayPolicy = MediaRelayPolicy.OFF,
    // Selected TURN relay endpoint (issue #53), separate from signaling
    // proxy/Tailscale relay fields. Defaults preserve existing behavior
    // (no endpoint configured); RELAY_ONLY with no valid endpoint is
    // refused by both engines, never direct media. The password rides the
    // same encrypted accounts blob as the other account passwords
    // (SipAccountRepository) and never enters the TURN descriptor spec.
    val turnRelayHost: String = "",
    val turnRelayPort: Int? = null,
    val turnRelayUsername: String = "",
    val turnRelayPassword: String = "",
    val turnRelayRealm: String = "",
    val turnRelayTransport: TurnRelayTransport = TurnRelayTransport.TLS,
    val transport: SipTransport = SipTransport.UDP,
    val preset: ProviderPreset = ProviderPreset.CUSTOM,
    val enabled: Boolean = true,
    // Issue #750 Part B: per-account video permission ("Video enabled").
    // Non-secret; persisted as video_enabled in the encrypted accounts store
    // (#851 step 3). Defaults true in memory; the audio-only classifier
    // (AudioOnlyProviderPolicy) still governs the engine's video capability.
    val videoEnabled: Boolean = true,
    val useEmbeddedTailscale: Boolean = false,
    val mediaEncryption: SipMediaEncryption = SipMediaEncryption.NONE,
    val mediaEncryptionMandatory: Boolean = false,
    val registerExpirySec: Int = 180,
    val keepAliveIntervalSec: Int = 25,
    val requiresPolicyReview: Boolean = false
) {
    val cleanUser: String
        get() = username.trim().substringBefore('@')

    val effectiveAuthUser: String
        get() = authUsername.trim().ifBlank { cleanUser }

    // NOTE: sipUri lives app-side as an extension (SignalingRoute.kt),
    // not on the model: it derives from the app-internal signaling-route
    // descriptor, and the model must stay free of that dependency so
    // SipAccount can move to :core-model (#11/#16). Do not re-add it here.

    val effectiveLabel: String
        get() = displayName.trim().ifBlank { domain.trim().ifBlank { cleanUser } }

    /**
     * Audit remainder 7 (issue #51): the generated data-class [toString]
     * would render every password if an account were ever interpolated
     * into a log line or exception. Keep the generated field layout but
     * replace the three password values with `<redacted>`; non-secret
     * fields (identity, hosts, ports, policy) stay visible for diagnosis.
     */
    override fun toString(): String =
        "SipAccount(id=$id, displayName=$displayName, callerIdName=$callerIdName," +
            " username=$username, authUsername=<redacted>, password=<redacted>," +
            " domain=$domain, port=$port, outboundProxy=$outboundProxy," +
            " signalingProxyType=$signalingProxyType, signalingProxyHost=$signalingProxyHost," +
            " signalingProxyPort=$signalingProxyPort," +
            " signalingProxyUsername=<redacted>," +
            " signalingProxyPassword=<redacted>," +
            " signalingProxyAuthRequired=$signalingProxyAuthRequired," +
            " signalingProxyTls=$signalingProxyTls, mediaRelayPolicy=$mediaRelayPolicy," +
            " turnRelayHost=$turnRelayHost, turnRelayPort=$turnRelayPort," +
            " turnRelayUsername=<redacted>, turnRelayPassword=<redacted>," +
            " turnRelayRealm=<redacted>," +
            " turnRelayTransport=$turnRelayTransport, transport=$transport, preset=$preset," +
            " enabled=$enabled, videoEnabled=$videoEnabled," +
            " useEmbeddedTailscale=$useEmbeddedTailscale," +
            " mediaEncryption=$mediaEncryption," +
            " mediaEncryptionMandatory=$mediaEncryptionMandatory," +
            " registerExpirySec=$registerExpirySec," +
            " keepAliveIntervalSec=$keepAliveIntervalSec," +
            " requiresPolicyReview=$requiresPolicyReview)"
}

data class AccountStatus(
    val accountId: String,
    val state: RegistrationState = RegistrationState.UNREGISTERED,
    val detail: String = "",
    // #864 part 1: structured sign-in fields. Engines populate them at the
    // registration seam; the sign-in factory reads them first and only falls
    // back to parsing the legacy detail prefix. Defaulted so every existing
    // constructor keeps compiling unchanged.
    val sipCode: Int? = null,
    val sipPhrase: String? = null,
    val signInAuthSent: Boolean = false,
    /**
     * #1227: true only when the server answered this registration OK
     * (the engine's Ok registration state; its Ok-equivalent). Refreshing /
     * send-time REGISTERED stays false so the coordinator never treats a
     * send-time status as a server answer.
     */
    val answered: Boolean = false,
    // #864 part 2: wall-clock ms of the first (still-live) ERROR report for
    // this detail. Appended defaulted field: every existing constructor and
    // copy() keeps compiling unchanged; stamped only by withFailureTime, read
    // by the account card's "More info" failure time. 0 = no failure time.
    val failedAtMs: Long = 0
)

/**
 * #864 part 2: carries the failure time onto a registration report so the SIP
 * account card's "More info" can show when the account first failed.
 *
 * Exactly these transitions, in order:
 *  - ERROR reaching a fresh-or-changed error (previous == null, previous not
 *    ERROR, or previous.detail != detail) stamps [nowMs]: a new failure, or
 *    a different one, starts its own clock.
 *  - ERROR repeating the SAME error (previous.state == ERROR and
 *    previous.detail == detail) keeps previous.failedAtMs so the card keeps
 *    showing the FIRST failure of this detail; a previous stamp of 0 falls
 *    back to [nowMs] so the time is never lost.
 *  - any non-ERROR report clears to 0: success (or registering again) ends
 *    the failure window.
 *
 * Pure: no clock, no storage, no Android; host-testable.
 */
fun AccountStatus.withFailureTime(previous: AccountStatus?, nowMs: Long): AccountStatus =
    when {
        state != RegistrationState.ERROR -> copy(failedAtMs = 0)
        previous == null || previous.state != RegistrationState.ERROR || previous.detail != detail ->
            copy(failedAtMs = nowMs)
        else -> copy(failedAtMs = previous.failedAtMs.takeIf { it != 0L } ?: nowMs)
    }

/**
 * Refusal detail for a relay-required account whose embedded (built-in)
 * Tailscale relay is not live (issue #752). One shared literal: the
 * Linphone gate produces it, Settings recognizes it to offer the
 * one-tap "Turn on Built-in Tailscale" action. Refusal semantics are
 * unchanged — this only names the state.
 */
const val BUILT_IN_TAILSCALE_OFFLINE_DETAIL = "Built-in Tailscale offline"

/** True only for the exact built-in-offline refusal (#752 actionable state). */
fun AccountStatus.isBuiltInTailscaleOffline(): Boolean =
    state == RegistrationState.UNREGISTERED && detail == BUILT_IN_TAILSCALE_OFFLINE_DETAIL

/** Maximum Caller ID name length (issues #516/#557): hard cap 15 chars
 * counting spaces (Steve decision 2026-12-19; voip.ms and carrier CNAM
 * both display at most 15). One limit shared by editor, import, storage
 * and both engines. */
const val CALLER_ID_NAME_MAX_LENGTH = 15

/**
 * Normalizes a Caller ID name for storage and From-header use (issue #516):
 * trims, drops non-ASCII and control characters and the header-breaking '"' / '\'
 * characters (keeps printable ASCII 0x20..0x7E only), and caps length at
 * [CALLER_ID_NAME_MAX_LENGTH]. The editor rejects invalid input with a visible
 * error; this is the defense-in-depth normalization for imported/provisioned
 * values. Pure and engine-neutral: both engines consume the result verbatim as
 * their From display name.
 */
fun sanitizeCallerIdName(raw: String): String {
    val cleaned = truncateCallerIdName(
        raw.filter { it.code in 0x20..0x7E && it != '"' && it != '\\' }
            .trim()
    )
    // A cut landing on a space must not send a trailing space.
    return cleaned.trimEnd()
}

/**
 * Length-only cap for the editor field (typing + paste): at most
 * [CALLER_ID_NAME_MAX_LENGTH] UTF-16 units, never splitting a surrogate
 * pair (emoji). Does not strip characters — validity feedback stays
 * visible via isValidCallerIdName; storage/import normalization is
 * [sanitizeCallerIdName]'s job.
 */
fun truncateCallerIdName(raw: String): String {
    val cut = raw.take(CALLER_ID_NAME_MAX_LENGTH)
    // take() counts UTF-16 units: never emit a lone trailing surrogate.
    val noLoneSurrogate =
        if (cut.lastOrNull()?.isHighSurrogate() == true) cut.dropLast(1) else cut
    // Only a CUT landing on a space trims: unconditionally trimming here
    // would eat a just-typed space mid-composition and make multi-word
    // names untypable in the editor (ccpump defect on #571). Under the cap
    // the raw value is returned (surrogate-safe) untouched.
    return if (raw.length > CALLER_ID_NAME_MAX_LENGTH) noLoneSurrogate.trimEnd() else noLoneSurrogate
}

/**
 * Issue #1374: default transport offered for a NEW SIP account, decided by the
 * account domain. sip2sip.info — case-insensitive, surrounding whitespace
 * ignored, optional trailing root dot, and its subdomains (same provider) —
 * defaults to TLS; every other domain keeps UDP.
 *
 * This is the NEW-account editor default only. [SipAccount]'s own data-class
 * default stays UDP so existing accounts, call sites and serialization do not
 * shift, provider presets keep their [ProviderPreset.defaultTransport], and an
 * existing account keeps its stored transport.
 *
 * "Ideally any provider that publishes a _sips SRV record" (issue body): a pure
 * offline helper cannot do DNS SRV, and live SRV discovery at editor time
 * needs a network lookup — deferred, not implemented here. Do NOT invent
 * network calls in the UI; scope stays sip2sip.info.
 */
fun defaultTransportForNewAccountDomain(domain: String?): SipTransport {
    val host = domain?.trim()?.lowercase()?.removeSuffix(".") ?: ""
    return if (host == "sip2sip.info" || host.endsWith(".sip2sip.info")) {
        SipTransport.TLS
    } else {
        SipTransport.UDP
    }
}
