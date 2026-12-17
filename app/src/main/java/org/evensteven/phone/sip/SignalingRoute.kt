package org.evensteven.phone.sip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipTransport

/**
 * Account fields that describe a signaling route, as plain inputs.
 *
 * Mirrors the [SipAccount] fields of the same names. [port] is nullable here
 * (unlike `SipAccount.port`, which always carries a value) so a pure caller
 * can express "no field port set"; the [SipAccount] adapter below always
 * passes the stored value. The remaining fields exist only for
 * dropped/clamped attribution (see [SignalingRoute.droppedOrClampedFields]).
 */
data class SignalingRouteInput(
    val domain: String,
    val port: Int? = null,
    val outboundProxy: String = "",
    val transport: SipTransport = SipTransport.UDP,
    val useEmbeddedTailscale: Boolean = false,
    val registerExpirySec: Int = 180,
    val keepAliveIntervalSec: Int = 25,
    val displayName: String = "",
)

/**
 * Pure signaling-route descriptor (issue #51, fixes A+B+C-lite).
 *
 * One parser for the route implied by a stored account, consumed by
 * LinphoneEngine, the EvenStevenApp relay lambda and BaresipSipEngine, so
 * the three call sites cannot disagree about host/port/transport again.
 * Pure JVM like SipTarget/EngineSelection: no Android imports.
 *
 * Decisions encoded here:
 * - Port precedence: an embedded string port and the `port` field both set
 *   and different refuses the account ([Refused] naming `port` plus
 *   the route-source field, `domain` or `outboundProxy`). Equal values are
 *   fine; embedded-only or field-only yields that port; neither yields a
 *   null [Spec.routePort], which rendering sites render as the transport
 *   default. Refusal (not silent choice) mirrors the SipAccountRecords
 *   unknown-value precedent.
 * - `requiresRelay` is exactly `useEmbeddedTailscale`. No domain/tailnet
 *   heuristic lives here; Linphone's pre-existing implicit-tailnet relay
 *   probe keeps its current behavior outside this descriptor.
 * - [Spec.identityHost] is the parsed bare host of `domain`. A non-blank
 *   `outboundProxy` overrides only the route host (and its embedded port);
 *   it never changes identity, and it never overrides transport: a
 *   `;transport=...` parameter in either string is rejected, not parsed
 *   (this kills the old duplicate-transport-parameter rendering).
 * - [Spec.tlsServerName] is [Spec.routeHostBare]: carried so the SOCKS/TLS
 *   work (#52) can bind verification to it. No SOCKS semantics are encoded.
 * - Bracketed IPv6 parses into bare + bracketed spec forms. Whether an
 *   engine can use an IPv6 literal is an engine-site decision (Linphone
 *   disables IPv6 core-wide and refuses there; Baresip carries it).
 * - Refusals name fields only. Engines must log field names, never the
 *   stored host/port values behind them.
 */
object SignalingRoute {

    data class Spec(
        val identityHost: String,
        val routeHostBare: String,
        val routeHostBracketed: String,
        val routePort: Int?,
        val transport: SipTransport,
        val tlsServerName: String,
        val requiresRelay: Boolean,
    ) : Result {
        /** True when the route host is an IPv6 literal (bare form holds ':'). */
        val routeIsIpv6Literal: Boolean get() = routeHostBare.contains(':')
    }

    /** [fields] are SipAccount field names only (`domain`, `outboundProxy`, `port`). */
    data class Refused(val fields: Set<String>) : Result

    sealed interface Result

    fun resolve(input: SignalingRouteInput): Result {
        if (input.port != null && input.port !in 1..65535) {
            return Refused(setOf("port"))
        }
        val domainParsed = parseHostPort(input.domain) ?: return Refused(setOf("domain"))
        val useProxy = input.outboundProxy.isNotBlank()
        val routeField = if (useProxy) "outboundProxy" else "domain"
        val routeParsed = if (useProxy) {
            parseHostPort(input.outboundProxy) ?: return Refused(setOf("outboundProxy"))
        } else {
            domainParsed
        }
        val embeddedPort = routeParsed.embeddedPort
        val fieldPort = input.port
        if (embeddedPort != null && fieldPort != null && embeddedPort != fieldPort) {
            return Refused(setOf("port", routeField))
        }
        val routeHostBare = routeParsed.hostBare
        return Spec(
            identityHost = domainParsed.hostBare,
            routeHostBare = routeHostBare,
            routeHostBracketed = if (routeParsed.bracketed || routeHostBare.contains(':')) {
                "[$routeHostBare]"
            } else {
                routeHostBare
            },
            routePort = embeddedPort ?: fieldPort,
            transport = input.transport,
            tlsServerName = routeHostBare,
            requiresRelay = input.useEmbeddedTailscale,
        )
    }

    fun resolve(account: SipAccount): Result = resolve(account.toSignalingRouteInput())

    /**
     * Best-effort attribution (fix C-lite, logging only): names of account
     * fields this engine does not apply as stored. Never causes a refusal.
     *
     * - Linphone: `keepAliveIntervalSec` always (per-account value is ignored
     *   for the global keepalive period), plus `registerExpirySec` when the
     *   stored value is outside the 60..120 clamp Linphone applies.
     * - Baresip: `displayName` when non-blank, because `toNative` carries no
     *   display-name field today. `registerExpirySec`/`keepAliveIntervalSec`
     *   are carried raw, and `useEmbeddedTailscale` is handled by refusal in
     *   the engine, not by attribution.
     */
    fun droppedOrClampedFields(input: SignalingRouteInput, engineKind: SipEngineKind): Set<String> =
        when (engineKind) {
            SipEngineKind.LINPHONE -> buildSet {
                add("keepAliveIntervalSec")
                if (input.registerExpirySec !in 60..120) add("registerExpirySec")
            }
            SipEngineKind.BARESIP -> buildSet {
                if (input.displayName.isNotBlank()) add("displayName")
            }
        }

    fun droppedOrClampedFields(account: SipAccount, engineKind: SipEngineKind): Set<String> =
        droppedOrClampedFields(account.toSignalingRouteInput(), engineKind)

    private data class ParsedHost(
        val hostBare: String,
        val bracketed: Boolean,
        val embeddedPort: Int?,
    )

    /**
     * Mirror of the SipTarget host parser, tightened for stored route
     * strings: strips a case-insensitive `sip:`/`sips:` scheme, accepts
     * bracketed IPv6 with optional `:port` and hostname/IPv4 with optional
     * `:port`, and rejects `;params`, userinfo (`@`), unbracketed IPv6
     * (more than one colon), bad ports and illegal host characters.
     * Returns null on any rejection; the caller names the field.
     */
    private fun parseHostPort(raw: String): ParsedHost? {
        var text = raw.trim()
        when {
            text.startsWith("sips:", ignoreCase = true) -> text = text.substring(5)
            text.startsWith("sip:", ignoreCase = true) -> text = text.substring(4)
        }
        if (text.isEmpty()) return null
        if (';' in text) return null
        if ('@' in text) return null
        if (text.any { it.isWhitespace() || it.isISOControl() }) return null

        if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close < 0) return null
            val inside = text.substring(1, close)
            if (inside.isEmpty()) return null
            if (!inside.all { it.isDigit() || it in "abcdefABCDEF:." }) return null
            // Brackets denote an IP literal; for this route parser that means
            // IPv6, which must contain a colon.
            if (':' !in inside) return null
            val rest = text.substring(close + 1)
            val embeddedPort = when {
                rest.isEmpty() -> null
                rest.startsWith(":") -> parsePort(rest.substring(1)) ?: return null
                else -> return null
            }
            return ParsedHost(hostBare = inside, bracketed = true, embeddedPort = embeddedPort)
        }

        if (text.count { it == ':' } > 1) return null
        val host = text.substringBefore(':')
        if (host.isEmpty()) return null
        if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) return null
        val embeddedPort = if (':' in text) {
            parsePort(text.substringAfter(':')) ?: return null
        } else {
            null
        }
        return ParsedHost(hostBare = host, bracketed = false, embeddedPort = embeddedPort)
    }

    private fun parsePort(text: String): Int? {
        if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
        val value = text.toIntOrNull() ?: return null
        return value.takeIf { it in 1..65535 }
    }
}

/** Stored-account adapter: always carries the stored `port` field value. */
internal fun SipAccount.toSignalingRouteInput() = SignalingRouteInput(
    domain = domain,
    port = port,
    outboundProxy = outboundProxy,
    transport = transport,
    useEmbeddedTailscale = useEmbeddedTailscale,
    registerExpirySec = registerExpirySec,
    keepAliveIntervalSec = keepAliveIntervalSec,
    displayName = displayName,
)
