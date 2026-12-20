package org.evensteven.phone.model

import androidx.annotation.StringRes
import org.evensteven.phone.R
import org.evensteven.phone.sip.identityHostBracketedOrRaw

val SipMediaEncryption.labelRes: Int
    get() = when (this) {
        SipMediaEncryption.NONE -> R.string.enc_none
        SipMediaEncryption.SRTP -> R.string.enc_srtp
        SipMediaEncryption.DTLS -> R.string.enc_dtls
        SipMediaEncryption.ZRTP -> R.string.enc_zrtp
    }

/** App-side localized label for the core-model [MediaRelayPolicy] enum (issue #53 editor). */
val MediaRelayPolicy.labelRes: Int
    @StringRes get() = when (this) {
        MediaRelayPolicy.OFF -> R.string.media_relay_policy_off
        MediaRelayPolicy.RELAY_PREFERRED -> R.string.media_relay_policy_preferred
        MediaRelayPolicy.RELAY_ONLY -> R.string.media_relay_policy_only
    }

/** App-side localized label for the core-model [TurnRelayTransport] enum (issue #53 editor). */
val TurnRelayTransport.labelRes: Int
    @StringRes get() = when (this) {
        TurnRelayTransport.TLS -> R.string.turn_relay_transport_tls
        TurnRelayTransport.TCP -> R.string.turn_relay_transport_tcp
        TurnRelayTransport.UDP -> R.string.turn_relay_transport_udp
    }

/** App-side localized name for the core-model [ProviderPreset] enum (#11 slice 2). */
val ProviderPreset.nameRes: Int?
    @StringRes get() = when (this) {
        ProviderPreset.LOCAL_PBX -> R.string.provider_local_name
        ProviderPreset.CUSTOM -> R.string.provider_custom_name
        else -> null
    }

/** App-side label for the core-model [RegistrationState] enum (#14 extraction). */
val RegistrationState.labelRes: Int
    @StringRes get() = when (this) {
        RegistrationState.UNREGISTERED -> R.string.reg_unregistered
        RegistrationState.REGISTERING -> R.string.reg_registering
        RegistrationState.REGISTERED -> R.string.reg_registered
        RegistrationState.ERROR -> R.string.reg_error
    }


/**
 * App-side localized message for a [org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory].
 * Retained with the retired dialer (audit remainder 6): no production code
 * produces a FailureCategory today; see the Socks5TlsDialer KDoc.
 */
val org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory.labelRes: Int
    @androidx.annotation.StringRes get() = when (this) {
        org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory.CertificateExpired,
        org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory.CertificateNotYetValid,
        org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory.CertificateDateInvalid ->
            org.evensteven.phone.R.string.cert_date_wrong
        else -> org.evensteven.phone.R.string.reg_error
    }
