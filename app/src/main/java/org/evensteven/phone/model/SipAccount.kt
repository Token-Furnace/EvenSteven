package org.evensteven.phone.model

/**
 * App-side localized message for a [org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory].
 * Retained with the retired dialer (audit remainder 6): no production code
 * produces a FailureCategory today; see the Socks5TlsDialer KDoc. The enum is
 * app-owned (#20 slice 2 classification B2), so this labelRes stays app-side.
 */
val org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory.labelRes: Int
    @androidx.annotation.StringRes get() = when (this) {
        org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory.CertificateExpired,
        org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory.CertificateNotYetValid,
        org.evensteven.phone.sip.Socks5TlsDialer.FailureCategory.CertificateDateInvalid ->
            org.evensteven.phone.R.string.cert_date_wrong
        else -> org.evensteven.phone.R.string.reg_error
    }
