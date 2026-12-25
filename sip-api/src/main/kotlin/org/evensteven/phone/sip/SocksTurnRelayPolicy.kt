package org.evensteven.phone.sip

import java.security.MessageDigest
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipTransport

/**
 * Pure, engine-neutral admission, NAT-policy, and relay-key matching rules for
 * the SOCKS5(+TURN) network plugin below all SIP engines (issues #52/#53).
 *
 * Shared by every [SipEngine] adapter so all engines enforce the exact same
 * fail-closed contract:
 * - `SOCKS5` + `RELAY_ONLY` resolves BOTH [SignalingRoute.resolve] and
 *   [MediaRelayGuard.resolveTurn] above the port, refuses invalid/blank TURN
 *   endpoints before consulting any provider, and admits via
 *   `socksTurnRelayProvider` without gating on native engine TURN capabilities
 *   or core-global forced ICE relay.
 * - `SOCKS5` without `RELAY_ONLY` uses `socksRelayProvider` (Slice A).
 * - `RELAY_ONLY` without `SOCKS5` stays gated on [nativeTurnRelayCapable]
 *   (fail-closed refusal when false; never falls back to direct).
 * - Plugin-relayed SOCKS5+TURN accounts ALWAYS disable engine STUN and ICE
 *   ([MediaNatMode.PLUGIN_RELAY_NO_STUN_ICE]); media flows exclusively through
 *   the local `127.0.0.1:<loopbackPort>` plugin leg.
 * - The network path does not decide about call encryption. Only the user's
 *   "Require encryption" setting refuses an unencrypted call ([EncryptionGuard],
 *   issue #50). TURN relays media without looking inside (RFC 8656 section 3),
 *   so plain RTP and SRTP travel through it alike.
 *
 * Pure JVM: no Android imports, no I/O, no passwords handled or logged.
 */
object SocksTurnRelayPolicy {

    enum class MediaNatMode {
        /** Standard public account: STUN enabled, ICE off. */
        DIRECT_WITH_STUN,
        /** Local LAN or Tailnet account: direct RTP, STUN disabled. */
        LOCAL_OR_TAILNET_DIRECT,
        /** Plugin-relayed SOCKS5+TURN account: STUN and ICE both explicitly disabled. */
        PLUGIN_RELAY_NO_STUN_ICE,
    }

    enum class RefusalKind {
        SOCKS_NON_TLS,
        SOCKS_UNAVAILABLE,
        SOCKS_TURN_UNAVAILABLE,
        TURN_INVALID,
        MEDIA_RELAY_UNAVAILABLE,
        /** Relay setup TLS failed on a certificate date error (#625). */
        TLS_CERT_DATE,
        /** Relay setup TLS failed because the server certificate is not trusted (#1116). */
        TLS_CERT_UNTRUSTED,
    }

    /**
     * Provider return codes encoding a relay-setup TLS certificate
     * failure (issue #625 Go leg for the date codes, #1116 for trust):
     * the bridge Ensure* functions return these negative codes instead
     * of a loopback port when the remote TLS handshake failed on an
     * expired / not-yet-valid certificate
     * (`relayTLSDateFailureCode` in tailscale-bridge) or because the
     * server certificate is not trusted (-4,
     * `relayTLSSetupFailureCode`). Providers pass them through
     * verbatim (never usable ports); [admit] maps them to
     * [RefusalKind.TLS_CERT_DATE] / [RefusalKind.TLS_CERT_UNTRUSTED].
     * Any other non-positive value is generic unavailability, unchanged.
     */
    const val SETUP_TLS_CERT_EXPIRED = -2
    const val SETUP_TLS_CERT_NOT_YET_VALID = -3
    const val SETUP_TLS_CERT_UNTRUSTED = -4

    sealed interface Admission {
        data object Standard : Admission

        /** Non-SOCKS `RELAY_ONLY` when a port natively claims TURN relay support. */
        data class NativeTurnRelay(val turn: MediaRelayGuard.TurnRelaySpec) : Admission

        /** Slice A: SOCKS5 signaling-only loopback plugin (non-`RELAY_ONLY`). */
        data class SocksSignalingOnly(val loopbackPort: Int) : Admission

        /** Full SOCKS5+TURN loopback plugin (`SOCKS5` + `RELAY_ONLY`). */
        data class SocksTurnPlugin(
            val loopbackPort: Int,
            val route: SignalingRoute.Spec,
            val turn: MediaRelayGuard.TurnRelaySpec,
        ) : Admission

        /** Fail-closed refusal naming only non-sensitive field names. */
        data class Refused(
            val kind: RefusalKind,
            val fields: Set<String>,
            /** Set only for [RefusalKind.TLS_CERT_DATE] (#625). */
            val certDateCause: CertDateCause? = null,
        ) : Admission
    }

    /**
     * Maps a provider return code to the dedicated date refusal
     * (#625), or null when the code is not a date code (generic
     * handling unchanged by callers).
     */
    private fun tlsDateRefusal(loopbackPort: Int?): Admission.Refused? = when (loopbackPort) {
        SETUP_TLS_CERT_EXPIRED -> Admission.Refused(
            kind = RefusalKind.TLS_CERT_DATE,
            fields = setOf("signalingProxyType"),
            certDateCause = CertDateCause.EXPIRED,
        )
        SETUP_TLS_CERT_NOT_YET_VALID -> Admission.Refused(
            kind = RefusalKind.TLS_CERT_DATE,
            fields = setOf("signalingProxyType"),
            certDateCause = CertDateCause.NOT_YET_VALID,
        )
        else -> null
    }

    /**
     * Maps a provider return code to the dedicated certificate-trust
     * refusal (#1116), or null when the code is not the trust code
     * (generic handling unchanged by callers).
     */
    private fun tlsTrustRefusal(loopbackPort: Int?): Admission.Refused? = when (loopbackPort) {
        SETUP_TLS_CERT_UNTRUSTED -> Admission.Refused(
            kind = RefusalKind.TLS_CERT_UNTRUSTED,
            fields = setOf("signalingProxyType"),
        )
        else -> null
    }

    /**
     * Decides per-account NAT/STUN/ICE mode. A SOCKS5+TURN plugin account
     * always disables both STUN and ICE regardless of domain shape.
     */
    fun natMode(
        viaSocksTurn: Boolean,
        isTailnet: Boolean,
        isLocalAddress: Boolean,
    ): MediaNatMode = when {
        viaSocksTurn -> MediaNatMode.PLUGIN_RELAY_NO_STUN_ICE
        isLocalAddress || isTailnet -> MediaNatMode.LOCAL_OR_TAILNET_DIRECT
        else -> MediaNatMode.DIRECT_WITH_STUN
    }

    /**
     * Shared account admission for SOCKS5 and TURN media relay policies.
     * Callers must resolve [SignalingRoute.resolve] first and pass the valid
     * [route] here. Never falls back to direct on any refusal.
     */
    fun admit(
        account: SipAccount,
        route: SignalingRoute.Spec,
        nativeTurnRelayCapable: Boolean,
        socksRelayProvider: (SipAccount) -> Int?,
        socksTurnRelayProvider: (SipAccount) -> Int?,
    ): Admission {
        val hasProxy = route.proxy != null
        val relayRequired = MediaRelayGuard.requiredRelay(account.mediaRelayPolicy)

        if (hasProxy && relayRequired) {
            if (route.transport != SipTransport.TLS) {
                return Admission.Refused(
                    kind = RefusalKind.SOCKS_NON_TLS,
                    fields = setOf("signalingProxyType", "transport"),
                )
            }
            val turn = when (val turnResult = MediaRelayGuard.resolveTurn(account)) {
                is MediaRelayGuard.TurnResult.Refused -> return Admission.Refused(
                    kind = RefusalKind.TURN_INVALID,
                    fields = turnResult.fields,
                )
                is MediaRelayGuard.TurnResult.Spec -> turnResult.turn
            }
            val loopbackPort = socksTurnRelayProvider(account)
            tlsDateRefusal(loopbackPort)?.let { return it }
            tlsTrustRefusal(loopbackPort)?.let { return it }
            if (loopbackPort == null || loopbackPort <= 0) {
                return Admission.Refused(
                    kind = RefusalKind.SOCKS_TURN_UNAVAILABLE,
                    fields = setOf("signalingProxyType", "mediaRelayPolicy"),
                )
            }
            return Admission.SocksTurnPlugin(
                loopbackPort = loopbackPort,
                route = route,
                turn = turn,
            )
        }

        if (hasProxy) {
            if (route.transport != SipTransport.TLS) {
                return Admission.Refused(
                    kind = RefusalKind.SOCKS_NON_TLS,
                    fields = setOf("signalingProxyType", "transport"),
                )
            }
            val loopbackPort = socksRelayProvider(account)
            tlsDateRefusal(loopbackPort)?.let { return it }
            tlsTrustRefusal(loopbackPort)?.let { return it }
            if (loopbackPort == null || loopbackPort <= 0) {
                return Admission.Refused(
                    kind = RefusalKind.SOCKS_UNAVAILABLE,
                    fields = setOf("signalingProxyType"),
                )
            }
            return Admission.SocksSignalingOnly(loopbackPort = loopbackPort)
        }

        if (relayRequired) {
            val turn = when (val turnResult = MediaRelayGuard.resolveTurn(account)) {
                is MediaRelayGuard.TurnResult.Refused -> return Admission.Refused(
                    kind = RefusalKind.TURN_INVALID,
                    fields = turnResult.fields,
                )
                is MediaRelayGuard.TurnResult.Spec -> turnResult.turn
            }
            if (!nativeTurnRelayCapable) {
                return Admission.Refused(
                    kind = RefusalKind.MEDIA_RELAY_UNAVAILABLE,
                    fields = setOf("mediaRelayPolicy"),
                )
            }
            return Admission.NativeTurnRelay(turn = turn)
        }

        return Admission.Standard
    }

    private const val HEX_DIGITS = "0123456789abcdef"

    /**
     * Exact Go bridge `userTag`: `"anon"` when [proxyUser] is empty, otherwise
     * the first 8 lowercase hex characters of `SHA-256(proxyUser)`.
     */
    fun userTag(proxyUser: String): String {
        if (proxyUser.isEmpty()) return "anon"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(proxyUser.toByteArray(Charsets.UTF_8))
        return buildString(8) {
            for (i in 0 until 4) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_DIGITS[b ushr 4])
                append(HEX_DIGITS[b and 0x0F])
            }
        }
    }

    /**
     * Exact Go `EnsureSocksTurnRelay` relay key format emitted to
     * `RelayEventCallback.OnRelayRebound(key)` and
     * `RelayEventCallback.OnRelayMediaFailed(key, reason)`:
     * `socksturn:<proxyHost>:<proxyPort>:<proxyTls>:<userTag>-><remoteHost>:<remotePort>/turn:<turnHost>:<turnPort>:<turnTransport>`
     *
     * Never log this key verbatim (it contains hostnames).
     */
    fun canonicalRelayKey(
        route: SignalingRoute.Spec,
        turn: MediaRelayGuard.TurnRelaySpec,
        defaultRemotePort: Int = route.transport.defaultPort,
    ): String {
        val proxy = route.proxy ?: return ""
        val remotePort = route.routePort ?: defaultRemotePort
        val tag = userTag(proxy.username)
        return "socksturn:${proxy.hostBare.trim()}:${proxy.port}:${proxy.tls}:$tag" +
            "->${route.routeHostBare.trim()}:$remotePort" +
            "/turn:${turn.hostBare.trim()}:${turn.port}:${turn.transport.name}"
    }

    /**
     * True when [relayKey] targets the SOCKS5+TURN account identified by
     * ([accountId], [route], [turn]):
     * - blank [relayKey] matches all active SOCKS5+TURN accounts (broadcast);
     * - exact [accountId] match;
     * - exact [canonicalRelayKey] match against the Go bridge event key.
     */
    fun matchesRelayKey(
        relayKey: String,
        accountId: String,
        route: SignalingRoute.Spec,
        turn: MediaRelayGuard.TurnRelaySpec,
        defaultRemotePort: Int = route.transport.defaultPort,
    ): Boolean {
        val trimmed = relayKey.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed == accountId) return true
        val canonical = canonicalRelayKey(route, turn, defaultRemotePort)
        return canonical.isNotEmpty() && trimmed == canonical
    }
}
