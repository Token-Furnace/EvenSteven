package org.evensteven.phone.model

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import org.evensteven.phone.R
import org.evensteven.phone.sip.SignalingProxyType
import java.util.UUID

enum class SipTransport(val label: String, val defaultPort: Int) {
    UDP("UDP", 5060),
    TCP("TCP", 5060),
    TLS("TLS", 5061)
}

enum class SipMediaEncryption(@StringRes val labelRes: Int, val shortLabel: String) {
    NONE(R.string.enc_none, ""),
    SRTP(R.string.enc_srtp, "SRTP"),
    DTLS(R.string.enc_dtls, "DTLS"),
    ZRTP(R.string.enc_zrtp, "ZRTP")
}

/**
 * Curated global catalog of popular VoIP / SIP providers across regions.
 * Brand names are universal proper nouns; LOCAL_PBX and CUSTOM use localized string resources.
 */
enum class ProviderPreset(
    @StringRes val nameRes: Int?,
    val brandName: String,
    val regionTag: String,
    val defaultDomain: String,
    val defaultPort: Int,
    val defaultTransport: SipTransport
) {
    LOCAL_PBX(
        nameRes = R.string.provider_local_name,
        brandName = "Local PBX / LAN",
        regionTag = "LAN",
        defaultDomain = "192.168.1.10",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    TAILSCALE_PBX(
        nameRes = null,
        brandName = "Tailscale PBX",
        regionTag = "Tailnet",
        defaultDomain = "pbx.ts.net",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    // Self-hosted: each company has its own SIP domain, so the domain is left for the user.
    Q_PBX(
        nameRes = null,
        brandName = "Q-PBX",
        regionTag = "Self-hosted",
        defaultDomain = "",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    LINPHONE(
        nameRes = null,
        brandName = "Linphone.org",
        regionTag = "Global",
        defaultDomain = "sip.linphone.org",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    VOIP_MS(
        nameRes = null,
        brandName = "VoIP.ms",
        regionTag = "US/CA",
        defaultDomain = "atlanta1.voip.ms",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    TELNYX(
        nameRes = null,
        brandName = "Telnyx",
        regionTag = "Global",
        defaultDomain = "sip.telnyx.com",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    TWILIO(
        nameRes = null,
        brandName = "Twilio",
        regionTag = "Global",
        defaultDomain = "example.pstn.twilio.com",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    ONSIP(
        nameRes = null,
        brandName = "OnSIP",
        regionTag = "US",
        defaultDomain = "sip.onsip.com",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    CALLCENTRIC(
        nameRes = null,
        brandName = "Callcentric",
        regionTag = "US/Intl",
        defaultDomain = "callcentric.com",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    SIPGATE(
        nameRes = null,
        brandName = "sipgate",
        regionTag = "DE/UK",
        defaultDomain = "sipgate.de",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    FRITZBOX(
        nameRes = null,
        brandName = "FRITZ!Box",
        regionTag = "DE/EU",
        defaultDomain = "fritz.box",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    OVH_TELECOM(
        nameRes = null,
        brandName = "OVHcloud",
        regionTag = "FR/EU",
        defaultDomain = "sip.ovh.net",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    ZADARMA(
        nameRes = null,
        brandName = "Zadarma",
        regionTag = "EU/Global",
        defaultDomain = "sip.zadarma.com",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    SIPNET(
        nameRes = null,
        brandName = "SIPNET",
        regionTag = "CIS/Global",
        defaultDomain = "sipnet.ru",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    MANGO_OFFICE(
        nameRes = null,
        brandName = "Mango Office",
        regionTag = "CIS",
        defaultDomain = "vpbx.mangosip.ru",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    BRASTEL(
        nameRes = null,
        brandName = "Brastel 050",
        regionTag = "JP",
        defaultDomain = "sip.brastel.ne.jp",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    CUSTOM(
        nameRes = R.string.provider_custom_name,
        brandName = "Custom SIP",
        regionTag = "",
        defaultDomain = "",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    )
}

enum class RegistrationState(@StringRes val labelRes: Int) {
    UNREGISTERED(R.string.reg_unregistered),
    REGISTERING(R.string.reg_registering),
    REGISTERED(R.string.reg_registered),
    ERROR(R.string.reg_error)
}

@Immutable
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

    val sipUri: String
        get() = "sip:$cleanUser@${domain.trim()}"

    val effectiveLabel: String
        get() = displayName.trim().ifBlank { domain.trim().ifBlank { cleanUser } }
}

@Immutable
data class AccountStatus(
    val accountId: String,
    val state: RegistrationState = RegistrationState.UNREGISTERED,
    val detail: String = ""
)
