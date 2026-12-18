package org.evensteven.phone.model

import java.util.UUID

data class SipAccount(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String,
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
    // Required media-relay policy (issue #53), separate from the signaling
    // proxy fields above. Defaults preserve existing behavior; RELAY_ONLY
    // is refused by both engines while no TURN relay can be configured.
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
    val transport: SipTransport = SipTransport.UDP,
    val preset: ProviderPreset = ProviderPreset.CUSTOM,
    val enabled: Boolean = true,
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
}

data class AccountStatus(
    val accountId: String,
    val state: RegistrationState = RegistrationState.UNREGISTERED,
    val detail: String = ""
)
