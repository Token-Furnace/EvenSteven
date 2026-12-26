package org.evensteven.phone.sip

import org.evensteven.phone.model.BUILT_IN_TAILSCALE_OFFLINE_DETAIL
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.CertDateClockSkew
import org.evensteven.phone.sip.MediaRelayGuard
import org.evensteven.phone.sip.SignalingRoute
import org.evensteven.phone.sip.SocksTurnRelayPolicy

/**
 * Pure, table-testable gate decision for one Linphone account before it
 * reaches liblinphone (#51 regression remainder: the Linphone adapter rows
 * execute on the JVM through this helper instead of source-pinned strings).
 *
 * Inputs are exactly the pieces `LinphoneEngine.syncAccounts` already holds
 * when the gate runs: the route resolution result, the shared
 * SOCKS5/SOCKS5+TURN admission (relay availability/port above the engine,
 * supplied lazily so a refused or IPv6-literal route never consults the
 * relay providers), the account fields and the provider seams. The verdict
 * replaces the engine's inline refusal branches; `LinphoneEngine` keeps
 * performing the side effects (removeAccount / listener / log) with
 * identical semantics.
 *
 * Decisions encoded here mirror `LinphoneEngine.syncAccounts` exactly:
 * - Refused route -> refuse; IPv6-literal route -> refuse (Linphone disables
 *   IPv6 core-wide); refused admission -> refuse per refusal kind;
 * - a proxy or relay never changes the user's "Require encryption" choice;
 * - mandatory encryption requires non-NONE media over TLS signalling;
 * - a required embedded relay needs a live loopback port (never direct);
 * - a wired relay-token provider must supply a token for relay accounts.
 * Refusals never fall back to direct; field/enum names only in logs.
 */
sealed class LinphoneAccountGate {

    /** Refuse the account. [log] is null when the engine logs nothing today. */
    data class Refused(
        val state: RegistrationState,
        val detail: String,
        val log: String? = null,
    ) : LinphoneAccountGate()

    /**
     * The account may be registered. [socksTurnRoute]/[socksTurnTurn]/
     * [socksTurnLoopbackPort] rebuild the engine's SOCKS+TURN binding for
     * [viaSocksTurn] plugin accounts; [registrationFields] feeds the
     * unchanged-account comparison inside `syncAccounts`.
     */
    data class Admitted(
        val routeSpec: SignalingRoute.Spec,
        val effectiveAccount: SipAccount,
        val socksLoopbackPort: Int?,
        val viaSocksTurn: Boolean,
        val socksTurnRoute: SignalingRoute.Spec?,
        val socksTurnTurn: MediaRelayGuard.TurnRelaySpec?,
        val socksTurnLoopbackPort: Int?,
        val relayPort: Int?,
        val relayToken: String?,
        val contactParams: String,
        val registrationFields: List<Any>,
    ) : LinphoneAccountGate() {
        // Issue #52 diagnostics scrubbing: the relay token is a credential and
        // registration fields carry secret fingerprints; a stray toString of
        // the verdict must never render either. Nested specs render only
        // safe scalars — their generated toString would print proxy/TURN
        // usernames and realm (ccpump #875 defect 1). equals/copy unchanged.
        override fun toString(): String {
            val proxy = routeSpec.proxy
            val proxyDesc = proxy?.let {
                "SignalingProxySpec(type=${it.type},hostBare=${it.hostBare},port=${it.port},tls=${it.tls})"
            } ?: "null"
            val turnRouteDesc = socksTurnRoute?.let {
                "Spec(identityHost=${it.identityHost},routePort=${it.routePort})"
            } ?: "null"
            val turnDesc = socksTurnTurn?.let {
                "TurnRelaySpec(hostBare=${it.hostBare},port=${it.port},transport=${it.transport})"
            } ?: "null"
            return "Admitted(routeSpec=Spec(identityHost=${routeSpec.identityHost},proxy=$proxyDesc)," +
                " effectiveAccount=$effectiveAccount," +
                " socksLoopbackPort=$socksLoopbackPort, viaSocksTurn=$viaSocksTurn," +
                " socksTurnRoute=$turnRouteDesc, socksTurnTurn=$turnDesc," +
                " socksTurnLoopbackPort=$socksTurnLoopbackPort, relayPort=$relayPort," +
                " relayToken=<redacted>, contactParams=<redacted>," +
                " registrationFields=[${registrationFields.size} fields])"
        }
    }
}

fun linphoneAccountGate(
    acc: SipAccount,
    route: SignalingRoute.Result,
    admission: () -> SocksTurnRelayPolicy.Admission,
    pushContactParamsProvider: () -> String?,
    embeddedTailscaleRelayProvider: (SipAccount) -> Int?,
    relayTokenProvider: ((SipAccount) -> String?)?,
    isTailscaleAddress: (String) -> Boolean = { false },
): LinphoneAccountGate {
    val routeSpec = when (route) {
        is SignalingRoute.Refused -> {
            return LinphoneAccountGate.Refused(
                state = RegistrationState.ERROR,
                detail = "Invalid SIP address",
                log = "account route refused: fields=" + route.fields.sorted().joinToString(","),
            )
        }
        is SignalingRoute.Spec -> {
            if (route.routeIsIpv6Literal) {
                return LinphoneAccountGate.Refused(
                    state = RegistrationState.ERROR,
                    detail = "Invalid SIP address",
                    log = "account route refused: IPv6 route literal unsupported by this engine",
                )
            }
            route
        }
    }

    // Shared SOCKS5 / SOCKS5+TURN admission (#52/#53, identical contract to
    // BaresipSipEngine): resolves the plugin loopback leg above the engine.
    val admissionResult = admission()
    val socksLoopbackPort: Int?
    val viaSocksTurn: Boolean
    val socksTurnRoute: SignalingRoute.Spec?
    val socksTurnTurn: MediaRelayGuard.TurnRelaySpec?
    val socksTurnLoopbackPort: Int?
    when (admissionResult) {
        is SocksTurnRelayPolicy.Admission.Refused -> {
            // Field/enum names only in logs; never stored host or secret values.
            return when (admissionResult.kind) {
                SocksTurnRelayPolicy.RefusalKind.SOCKS_NON_TLS ->
                    LinphoneAccountGate.Refused(
                        state = RegistrationState.UNREGISTERED,
                        detail = "Signaling proxy unavailable",
                        log = "account signaling proxy refused: fields=signalingProxyType,transport",
                    )
                SocksTurnRelayPolicy.RefusalKind.SOCKS_UNAVAILABLE ->
                    LinphoneAccountGate.Refused(
                        state = RegistrationState.UNREGISTERED,
                        detail = "Signaling proxy unavailable",
                        log = "account signaling proxy refused: fields=signalingProxyType",
                    )
                SocksTurnRelayPolicy.RefusalKind.SOCKS_TURN_UNAVAILABLE ->
                    LinphoneAccountGate.Refused(
                        state = RegistrationState.UNREGISTERED,
                        detail = "SOCKS+TURN relay unavailable",
                        log = "account socks+turn relay refused: fields=signalingProxyType,mediaRelayPolicy",
                    )
                SocksTurnRelayPolicy.RefusalKind.TURN_INVALID ->
                    LinphoneAccountGate.Refused(
                        state = RegistrationState.ERROR,
                        detail = "relay-only media unavailable",
                        log = "account media relay refused: fields=" + admissionResult.fields.sorted().joinToString(","),
                    )
                SocksTurnRelayPolicy.RefusalKind.MEDIA_RELAY_UNAVAILABLE ->
                    LinphoneAccountGate.Refused(
                        state = RegistrationState.ERROR,
                        detail = "relay-only media unavailable",
                        log = "account media relay refused: fields=mediaRelayPolicy mode=" + acc.mediaRelayPolicy.name,
                    )
                SocksTurnRelayPolicy.RefusalKind.TLS_CERT_DATE ->
                    LinphoneAccountGate.Refused(
                        state = RegistrationState.ERROR,
                        detail = "Signaling proxy unavailable" +
                            CertDateClockSkew.detailSuffix(admissionResult.certDateCause),
                        log = "account signaling proxy refused: fields=signalingProxyType certDate=" +
                            admissionResult.certDateCause,
                    )
                SocksTurnRelayPolicy.RefusalKind.TLS_CERT_UNTRUSTED ->
                    LinphoneAccountGate.Refused(
                        state = RegistrationState.ERROR,
                        detail = "Server certificate not trusted",
                        log = "account signaling proxy refused: fields=signalingProxyType certTrust=untrusted",
                    )
            }
        }
        is SocksTurnRelayPolicy.Admission.SocksTurnPlugin -> {
            socksLoopbackPort = admissionResult.loopbackPort
            viaSocksTurn = true
            socksTurnRoute = admissionResult.route
            socksTurnTurn = admissionResult.turn
            socksTurnLoopbackPort = admissionResult.loopbackPort
        }
        is SocksTurnRelayPolicy.Admission.SocksSignalingOnly -> {
            socksLoopbackPort = admissionResult.loopbackPort
            viaSocksTurn = false
            socksTurnRoute = null
            socksTurnTurn = null
            socksTurnLoopbackPort = null
        }
        SocksTurnRelayPolicy.Admission.Standard,
        is SocksTurnRelayPolicy.Admission.NativeTurnRelay -> {
            socksLoopbackPort = null
            viaSocksTurn = false
            socksTurnRoute = null
            socksTurnTurn = null
            socksTurnLoopbackPort = null
        }
    }

    // Issue #50: mandatory media encryption is a setup refusal, not a
    // per-call hope. Mirrors BaresipSipEngine.validateAccount:
    // mandatory+NONE or mandatory over non-TLS signalling is refused
    // here (removeAccount + ERROR + field-name log) so such an account
    // can never be registered and never pin a null requirement that
    // would let clear media flow.
    if (acc.mediaEncryptionMandatory && acc.mediaEncryption == SipMediaEncryption.NONE) {
        return LinphoneAccountGate.Refused(
            state = RegistrationState.ERROR,
            detail = "mandatory encryption unavailable",
            log = "account mandatory encryption refused: fields=mediaEncryptionMandatory,mediaEncryption",
        )
    }
    if (acc.mediaEncryptionMandatory && acc.transport != SipTransport.TLS) {
        return LinphoneAccountGate.Refused(
            state = RegistrationState.ERROR,
            detail = "mandatory encryption unavailable",
            log = "account mandatory encryption refused: fields=mediaEncryptionMandatory,transport",
        )
    }
    // Per-account path binding (#52/#53): a SOCKS(+TURN)-bound account uses
    // the plugin loopback port; tailnet relay applies only to non-proxy
    // accounts (unchanged).
    val relayWanted = routeSpec.proxy == null && (routeSpec.requiresRelay ||
        isTailscaleAddress(routeSpec.routeHostBare) ||
        isTailscaleAddress(routeSpec.identityHost))
    val relayPort = socksLoopbackPort ?: if (relayWanted) {
        embeddedTailscaleRelayProvider(acc)
    } else {
        null
    }
    // Issue #598: certificate-date failure on the embedded-Tailscale
    // TLS leg (EnsureSipRelay -2/-3, #625 parity) renders the same
    // dedicated clock-skew refusal as the plugin legs instead of the
    // generic offline detail. The codes are never usable ports.
    val tlsDateCause = when (relayPort) {
        SocksTurnRelayPolicy.SETUP_TLS_CERT_EXPIRED -> CertDateCause.EXPIRED
        SocksTurnRelayPolicy.SETUP_TLS_CERT_NOT_YET_VALID -> CertDateCause.NOT_YET_VALID
        else -> null
    }
    if (tlsDateCause != null) {
        return LinphoneAccountGate.Refused(
            state = RegistrationState.ERROR,
            detail = "Signaling proxy unavailable" +
                CertDateClockSkew.detailSuffix(tlsDateCause),
            log = "account signaling proxy refused: fields=signalingProxyType certDate=" +
                tlsDateCause,
        )
    }
    // Issue #1116: certificate-not-trusted on the embedded-Tailscale TLS
    // leg (EnsureSipRelay -4) renders the plain-words refusal instead of
    // the generic offline detail — checked BEFORE the offline refusal and
    // the token gate below, which would otherwise swallow the negative
    // setup code into "Built-in Tailscale offline".
    if (relayPort == SocksTurnRelayPolicy.SETUP_TLS_CERT_UNTRUSTED) {
        return LinphoneAccountGate.Refused(
            state = RegistrationState.ERROR,
            detail = "Server certificate not trusted",
            log = "account signaling proxy refused: fields=signalingProxyType certTrust=untrusted",
        )
    }
    if (routeSpec.proxy == null && routeSpec.requiresRelay && (relayPort == null || relayPort <= 0)) {
        return LinphoneAccountGate.Refused(
            state = RegistrationState.UNREGISTERED,
            detail = BUILT_IN_TAILSCALE_OFFLINE_DETAIL,
        )
    }
    // Fail-closed token gate (#509 HOLD): a wired token provider that
    // cannot supply a token for a relay account refuses the account (same
    // statuses as relay-unavailable) instead of silently registering
    // tokenless with the gate unarmed.
    val relayToken = if (relayPort != null && relayPort > 0) {
        relayTokenProvider?.invoke(acc)
    } else {
        null
    }
    if (relayTokenGate(relayPort, relayToken, relayTokenProvider != null) ==
        RelayTokenGate.MissingToken
    ) {
        return LinphoneAccountGate.Refused(
            state = RegistrationState.UNREGISTERED,
            detail = if (routeSpec.proxy != null) "Signaling proxy unavailable" else BUILT_IN_TAILSCALE_OFFLINE_DETAIL,
            log = "account relay token unavailable: fields=relayToken",
        )
    }
    val contactParams = relayContactUriParams(
        pushContactParamsProvider().orEmpty(),
        relayToken,
    )
    val fields = acc.linphoneRegistrationFields(relayPort, contactParams)
    return LinphoneAccountGate.Admitted(
        routeSpec = routeSpec,
        effectiveAccount = acc,
        socksLoopbackPort = socksLoopbackPort,
        viaSocksTurn = viaSocksTurn,
        socksTurnRoute = socksTurnRoute,
        socksTurnTurn = socksTurnTurn,
        socksTurnLoopbackPort = socksTurnLoopbackPort,
        relayPort = relayPort,
        relayToken = relayToken,
        contactParams = contactParams,
        registrationFields = fields,
    )
}
