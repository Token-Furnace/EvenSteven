package org.evensteven.phone.sip

import org.evensteven.phone.model.RegistrationState

/**
 * Issue #755: pure transport-liveness policy shared by both SIP engines
 * (the Linphone engine and the baresip engine) above the port.
 *
 * Defect: a silently dead SIP TLS transport (e.g. the built-in Tailscale
 * route idling out) left the account UI showing "Online • OK" until the next
 * registration cycle happened to fail: nothing between registration cycles
 * proved the connection was still alive, and no transport failure reached the
 * account state the UI reads.
 *
 * One policy, both engines:
 * - [KEEPALIVE_INTERVAL_MS] schedules periodic liveness probes; a REGISTER on
 *   the existing transport doubles as keepalive and as an end-to-end proof
 *   (socket writes on the embedded-relay loopback leg succeed even when the
 *   remote route is dead, so only an end-to-end transaction proves liveness);
 * - [liveness] turns last-successful-traffic timestamps plus explicit failure
 *   signals (socket error, failed keepalive/write, REGISTER timeout) into the
 *   ALIVE/DEAD/UNKNOWN verdict;
 * - [reregisterDelayMs] makes the first re-register after failure immediate
 *   and composes later attempts with the historical recovery ladder
 *   ([REREGISTER_BACKOFF_MS], the values the full engine's recovery backoff
 *   has always used — now the single source for both engines);
 * - [honestRegistrationState] maps registered-but-dead to ERROR so the
 *   account UI can never show "Online • OK" for a transport known dead.
 *
 * Pure and engine-neutral: no Android types, no engine types, no clock reads
 * (callers pass a monotonic clock — e.g. elapsedRealtime — for [nowMs] and
 * the timestamps). Table-testable, #625/#689 pure-seam shape.
 */
object TransportLivenessPolicy {

    /** Registration expiry enforced by the PBX and clamped by the engines (issue #755). */
    const val REGISTRATION_EXPIRY_MS = 120_000L

    /**
     * App-level keepalive/liveness probe interval: 30s.
     *
     * Justification: one quarter of the 120s registration expiry (three probe
     * chances before expiry) and below typical NAT idle timeouts. The
     * engine-native warm keepalives stay below it — Linphone SDK keepalive
     * (`keepalive_period` 15s, CRLF-level) — this interval schedules the
     * end-to-end proof and the dead verdict, not the warm pings. The baresip
     * per-account `keepAliveIntervalSec` (default 25s) is carried to the
     * native shim but discarded there (pinned baresip 4.14.0 exposes no
     * per-UA keepalive setter), so baresip liveness rests on this chain.
     */
    const val KEEPALIVE_INTERVAL_MS = 30_000L

    /**
     * Stale-traffic window (two consecutive missed probe windows), still
     * under the 120s expiry so a re-register fires before the registration
     * can lapse.
     *
     * #866: reaching this age is NOT proof that the flow is broken - a
     * healthy idle REGISTER sawtooth regularly reaches 55-58s, and a
     * Handler tick deferred by CPU sleep can sample it even later. The
     * Linphone keepalive tick therefore only probes at this age and needs
     * [PROBE_TIMEOUT_MS] of unanswered probe (or a Failed registration
     * callback) before publishing DEAD. The baresip chain still consumes
     * the age branch of [liveness]; it has no probe-outcome signal wired
     * yet.
     */
    const val DEAD_AFTER_MS = 2 * KEEPALIVE_INTERVAL_MS

    /**
     * How long an unanswered keepalive REGISTER probe may stay in flight
     * (measured on a clock that the app can actually run on, i.e.
     * SystemClock.uptimeMillis: CPU sleep must not age it) before it counts
     * as an explicit failure (#866).
     *
     * RFC 3261 §17.1.2.2: a non-INVITE transaction times out after Timer F
     * (64*T1 = 32s with T1 = 500ms). 35s keeps a 3s margin above the
     * stack's own timeout so the app never races a final response that the
     * transaction still considers possible. A REGISTER with no response
     * past Timer F is a failed transaction - the explicit failure that
     * [liveness]'s age branch alone can never prove.
     */
    const val PROBE_TIMEOUT_MS = 35_000L

    /**
     * Re-register ladder after the immediate first attempt — the historical
     * Linphone recovery backoff values, consolidated as the single source
     * for both engines (one tool per job).
     */
    val REREGISTER_BACKOFF_MS = longArrayOf(3_000L, 6_000L, 12_000L, 20_000L, 30_000L)

    /**
     * Fast recovery attempts that walk [REREGISTER_BACKOFF_MS] in full.
     *
     * Attempts after this many keep retrying forever at the ladder's last
     * value ([REREGISTER_BACKOFF_MS].last() = 30 s plus at most
     * [REREGISTER_JITTER_MS]): a registration that cannot be refreshed must
     * keep trying until the server answers, not give up. RFC 3261 §10.2.4:
     * "Each UA is responsible for refreshing the bindings that it has
     * previously established"; RFC 5626 §4.4: "If a flow with a
     * registration has failed, the UA follows the procedures in Section
     * 4.2 to form a new flow to replace the failed one." The engine clamp
     * is 60..120 s expiry (the adapter's registration `expires` parameter),
     * so 30 s is
     * expiry/2 at the shortest expiry and expiry/4 at the longest: two to
     * four small REGISTERs per expiry window bound the radio cost while
     * keeping recovery within ~35 s of the server returning. The SDK's own
     * refresher retry (45-75 s randomized, belle-sip refresher.c) stays a
     * lower-layer backstop, never the EvenSteven promise.
     */
    const val REREGISTER_FAST_ATTEMPTS = 6

    /**
     * Deterministic spread added to capped re-register rungs so a fleet
     * that lost the same PBX does not return in one synchronized burst
     * (RFC 5626 §4.4 recommends randomizing keep-alive intervals: "the UA
     * SHOULD send its keep-alives so that the interval between each
     * keep-alive is randomly distributed between 80% and 100% of the
     * server-provided time"). Applied only after [REREGISTER_FAST_ATTEMPTS]
     * so the historical ladder evidence stays byte-identical.
     */
    const val REREGISTER_JITTER_MS = 5_000L

    /** Honest detail text when a registered account's transport is known dead. */
    const val DEAD_TRANSPORT_DETAIL = "connection lost"

    /** Transport liveness verdict. UNKNOWN never claims alive or dead. */
    enum class Liveness { UNKNOWN, ALIVE, DEAD }

    /**
     * Explicit transport-failure signals that force the DEAD verdict
     * (issue #755 acceptance 2), regardless of traffic recency.
     */
    enum class TransportFailure {
        /** Socket/transport error surfaced by the engine or port. */
        SOCKET_ERROR,

        /** A keepalive/write on the connection failed. */
        KEEPALIVE_FAILURE,

        /** A REGISTER transaction timed out against the connection. */
        REGISTER_TIMEOUT,
    }

    /**
     * True when a liveness probe is due: [nowMs] - [lastSuccessfulTrafficMs]
     * has reached [intervalMs]. Zero/negative (unknown/never-registered)
     * timestamps fail safe to due, so a caller that probes only established
     * accounts never skips one.
     */
    fun keepaliveDue(
        lastSuccessfulTrafficMs: Long,
        nowMs: Long,
        intervalMs: Long = KEEPALIVE_INTERVAL_MS,
    ): Boolean {
        if (intervalMs <= 0L) return false
        if (lastSuccessfulTrafficMs <= 0L) return true
        return nowMs - lastSuccessfulTrafficMs >= intervalMs
    }

    /**
     * Dead-transport verdict. Any explicit [failure] (socket error, failed
     * keepalive/write, REGISTER timeout) is DEAD regardless of how recent
     * the last traffic was. Otherwise: no successful traffic for
     * [DEAD_AFTER_MS] or more is DEAD (missed probe windows); a
     * never-registered/unknown timestamp is UNKNOWN (never claims alive);
     * fresh traffic is ALIVE.
     *
     * #866: the age branch is a legacy conservative signal, not proof - a
     * caller that can observe probe outcomes (the Linphone keepalive tick)
     * must gate DEAD on an explicit failure instead and
     * treat age as a reason to probe only. See [PROBE_TIMEOUT_MS].
     */
    fun liveness(
        lastSuccessfulTrafficMs: Long,
        nowMs: Long,
        failure: TransportFailure? = null,
    ): Liveness = when {
        failure != null -> Liveness.DEAD
        lastSuccessfulTrafficMs <= 0L -> Liveness.UNKNOWN
        nowMs - lastSuccessfulTrafficMs >= DEAD_AFTER_MS -> Liveness.DEAD
        else -> Liveness.ALIVE
    }

    /**
     * Re-register trigger delay: the first attempt ([failureCount] <= 1) is
     * immediate (acceptance 2: prompt, never waiting for expiry); later
     * consecutive attempts compose with the existing [REREGISTER_BACKOFF_MS]
     * ladder, capped at its last element. Past
     * [REREGISTER_FAST_ATTEMPTS] the cap never grows, and [jitterMs] is
     * added (clamped to [REREGISTER_JITTER_MS]) to spread fleet retries;
     * the fast ladder is never jittered so historical evidence lines keep
     * their exact timing.
     */
    fun reregisterDelayMs(failureCount: Int, jitterMs: Long = 0L): Long {
        if (failureCount <= 1) return 0L
        val base = REREGISTER_BACKOFF_MS[(failureCount - 2).coerceAtMost(REREGISTER_BACKOFF_MS.lastIndex)]
        if (failureCount <= REREGISTER_FAST_ATTEMPTS) return base
        return base + jitterMs.coerceIn(0L, REREGISTER_JITTER_MS)
    }

    /**
     * Honest-state mapping (engine-neutral, acceptance 2): a transport known
     * dead must never surface as registered/online. Only REGISTERED+DEAD
     * changes (to ERROR); ALIVE/UNKNOWN never downgrade a healthy or
     * unproven state, and other states pass through untouched.
     */
    fun honestRegistrationState(reported: RegistrationState, liveness: Liveness): RegistrationState =
        if (liveness == Liveness.DEAD && reported == RegistrationState.REGISTERED) {
            RegistrationState.ERROR
        } else {
            reported
        }

    /**
     * Dead-episode hold (checker E1 follow-up): while an account's dead
     * episode is reported, a non-establishing registration callback
     * (REGISTERED-mapped refresh evidence or REGISTERING) must not
     * overwrite the honest ERROR state — the episode ends only on an
     * establishing success, which clears the caller's dead-reported flag
     * before consulting this predicate. Terminal/other states (already
     * honest) pass through untouched.
     */
    fun deadEpisodeHoldsHonestError(deadReported: Boolean, state: RegistrationState): Boolean =
        deadReported &&
            (state == RegistrationState.REGISTERED || state == RegistrationState.REGISTERING)
}
