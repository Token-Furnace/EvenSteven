package org.evensteven.phone.sip

import org.evensteven.phone.model.MediaRelayPolicy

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
 * cannot be honored per-account on Linphone today. The caveat is moot
 * while no TURN endpoint or credential field exists: RELAY_ONLY accounts
 * are refused at account-add time by both engines (fail-closed, never
 * direct), so no account that requires a relay ever reaches the Core.
 * Any future enablement must first resolve the mixed-policy question
 * (refuse mixed sets, or accept global-when-any) with the maintainer.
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
}
