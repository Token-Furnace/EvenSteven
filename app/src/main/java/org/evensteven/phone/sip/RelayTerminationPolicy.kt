package org.evensteven.phone.sip

/**
 * Pure grace-period policy for relay-required SIP calls (issue #53).
 *
 * Android-free and clock-free: [nowMs] is injected so the decision is
 * fully unit-testable. Callers own the per-call first-non-relay timestamp
 * and all termination/logging plumbing.
 *
 * A relay is considered established only when [iceStateName] is exactly
 * `"RelayConnection"` (the `IceState` enum name surfaced by call stats).
 * Any other present value, and null/unknown, is treated as non-relay.
 *
 * When relay is required and the current observation is non-relay:
 * - [Decision.START_GRACE] when no first-seen timestamp exists yet, or the
 *   recorded window has not elapsed (`nowMs - firstNonRelayAtMs < graceMs`).
 * - [Decision.TERMINATE] only when a first-seen timestamp exists and the
 *   non-relay condition has been sustained for at least [graceMs].
 *
 * When relay is required and ICE is `RelayConnection`, the decision is
 * [Decision.FORWARD] and the caller must clear any recorded first-seen
 * timestamp (grace reset). When relay is not required, the decision is
 * always [Decision.FORWARD].
 */
internal object RelayTerminationPolicy {

    enum class Decision {
        Forward,
        Terminate,
        StartGrace,
    }

    fun decide(
        relayRequired: Boolean,
        iceStateName: String?,
        firstNonRelayAtMs: Long?,
        nowMs: Long,
        graceMs: Long = 3_000L,
    ): Decision {
        if (!relayRequired) return Decision.Forward
        if (iceStateName == "RelayConnection") return Decision.Forward
        val firstSeen = firstNonRelayAtMs ?: return Decision.StartGrace
        return if (nowMs - firstSeen >= graceMs) {
            Decision.Terminate
        } else {
            Decision.StartGrace
        }
    }
}
