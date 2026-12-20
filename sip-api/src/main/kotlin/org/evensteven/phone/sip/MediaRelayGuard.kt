package org.evensteven.phone.sip

import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.TurnRelayTransport

/**
 * Pure media-relay policy predicate (issue #53).
 *
 * Modeled on the pure-policy precedent (see `SignalingRoute` and the
 * mandatory-encryption handling in `BaresipSipEngine`): Android-free, no
 * I/O, engines only enforce. This is the media counterpart of — and must
 * not be confused with — `SignalingRoute.requiresRelay`, which means
 * *signaling* via the embedded tsnet relay.
 *
 * Decisions encoded here:
 * - Only [MediaRelayPolicy.RELAY_ONLY] *requires* a relay.
 *   [MediaRelayPolicy.RELAY_PREFERRED] is advisory only until a TURN
 *   surface exists: [requiredRelay] is false for it today, so [decide]
 *   forwards direct media exactly as [MediaRelayPolicy.OFF] does. Naming
 *   PREFERRED must never be mistaken for enforcement.
 * - [decide] terminates whenever a relay is required and the negotiated
 *   ICE state is not exactly `"RelayConnection"` (the `IceState` enum
 *   name carried in `SipCallStatsSnapshot.iceState`): host, reflexive,
 *   failed, in-progress, not-activated, unknown and null all terminate.
 *   Never fall back to direct media, and never infer relay use from
 *   anything besides that exact state name — an SRTP-protected call is
 *   not thereby a relayed call.
 *
 * Core-global caveat (why account-add refusal exists today): liblinphone
 * forced ICE relay (`Core.setForcedIceRelayEnabled`) is Core-global, not
 * per-account — enabling it for one RELAY_ONLY account could force relay
 * for every account sharing the Core. Mixed-policy account sets therefore
 * cannot be honored per-account on Linphone today. TURN endpoint fields
 * now exist on the account and resolve via [resolveTurn], but no engine
 * can yet restrict media to the selected relay per-account: RELAY_ONLY
 * accounts are refused at account-add time by both engines (fail-closed,
 * never direct) — Linphone unconditionally (core-global forced relay),
 * baresip unconditionally too (audit remainder 4: admission passes
 * `nativeTurnRelayCapable=false` until a `RelayTerminationPolicy`-
 * equivalent guard exists on that engine; the SOCKS+TURN plugin path
 * below both engines is the only relayed path today). Any Linphone
 * enablement must first resolve the mixed-policy question (refuse mixed
 * sets, or accept global-when-any) with the maintainer.
 *
 * Not yet consumed by the media path: [decide] is staged for per-call
 * enforcement once TURN/ICE can actually be enabled. Today the gate is
 * at account-add time only ([requiredRelay] in each engine's account
 * validation), plus the negotiated-ICE-state attribution in call stats.
 */
object MediaRelayGuard {

    enum class Decision {
        Forward,
        Terminate,
    }

    /** True only for [MediaRelayPolicy.RELAY_ONLY]. */
    fun requiredRelay(policy: MediaRelayPolicy): Boolean =
        policy == MediaRelayPolicy.RELAY_ONLY

    /**
     * [Terminate] iff a relay is [required] and [negotiatedIceState] is
     * not exactly `"RelayConnection"`; otherwise [Decision.Forward].
     */
    fun decide(required: Boolean, negotiatedIceState: String?): Decision =
        if (required && negotiatedIceState != "RelayConnection") {
            Decision.Terminate
        } else {
            Decision.Forward
        }

    // ------------------------------------------------ TURN endpoint (issue #53)

    /** Default TURN port when neither field nor embedded port is set. */
    const val DEFAULT_TURN_PORT: Int = 3478

    /**
     * Resolved TURN endpoint. Deliberately password-free (mirrors
     * [SignalingProxySpec]): credentials beyond the username are resolved
     * at the engine edge from the stored account. [hostBare] is unbracketed;
     * IPv6 literals are carried bare like the signaling route descriptor.
     */
    data class TurnRelaySpec(
        val hostBare: String,
        val port: Int,
        val username: String,
        val realm: String,
        val transport: TurnRelayTransport = TurnRelayTransport.TLS,
    ) {
        val hostIsIpv6Literal: Boolean get() = hostBare.contains(':')
    }

    sealed interface TurnResult {
        data class Spec(val turn: TurnRelaySpec) : TurnResult

        /** [fields] are SipAccount field names only (`turnRelayHost`/`turnRelayPort`). */
        data class Refused(val fields: Set<String>) : TurnResult
    }

    /** Account fields describing a TURN endpoint, as plain inputs. */
    data class TurnRelayInput(
        val host: String,
        val port: Int? = null,
        val username: String = "",
        val realm: String = "",
        val transport: TurnRelayTransport = TurnRelayTransport.TLS,
    )

    /**
     * Resolve the selected TURN endpoint (issue #53). Host/port validation
     * delegates to the signaling-route parser so stored-host rules (scheme
     * stripping, bracketed IPv6, embedded-vs-field port conflicts, `;`
     * parameter rejection) match exactly; a refusal names the TURN field(s),
     * not the route fields. Port resolution: field port, else embedded
     * port, else [DEFAULT_TURN_PORT]. A blank host is a refusal naming
     * `turnRelayHost` — RELAY_ONLY with no endpoint must never silently
     * become direct media.
     */
    fun resolveTurn(input: TurnRelayInput): TurnResult {
        if (input.port != null && input.port !in 1..65535) {
            return TurnResult.Refused(setOf("turnRelayPort"))
        }
        if (input.host.isBlank()) {
            return TurnResult.Refused(setOf("turnRelayHost"))
        }
        val route = SignalingRoute.resolve(
            SignalingRouteInput(domain = input.host, port = input.port)
        )
        return when (route) {
            is SignalingRoute.Spec -> TurnResult.Spec(
                TurnRelaySpec(
                    hostBare = route.routeHostBare,
                    port = route.routePort ?: DEFAULT_TURN_PORT,
                    username = input.username,
                    realm = input.realm,
                    transport = input.transport,
                )
            )
            is SignalingRoute.Refused -> TurnResult.Refused(
                route.fields.map { field ->
                    if (field == "port") "turnRelayPort" else "turnRelayHost"
                }.toSet()
            )
        }
    }
}

/**
 * Stored-account adapter (#21 slice 2): account-facing overload over the
 * pure [MediaRelayGuard.resolveTurn] input form. Moved from :app's
 * MediaRelayGuard.kt (where it was internal) now that SipAccount lives
 * in :core-model, so engine modules can consume it.
 */
fun MediaRelayGuard.resolveTurn(account: SipAccount): MediaRelayGuard.TurnResult =
    resolveTurn(
        MediaRelayGuard.TurnRelayInput(
            host = account.turnRelayHost,
            port = account.turnRelayPort,
            username = account.turnRelayUsername,
            realm = account.turnRelayRealm,
            transport = account.turnRelayTransport,
        )
    )
