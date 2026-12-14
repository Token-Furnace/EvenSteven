package org.evensteven.phone.screening

/**
 * WORK479 - integration of the #36 screening policy (work454) with the #35
 * role gateway (work440) in one testable module. TEMP-SCRATCH: no production
 * UI, no permission, no service activation.
 *
 * Fail-open contract for incoming calls:
 *  - unsupported OS (< SDK 29)          -> respond ALLOW
 *  - stale role snapshot               -> respond ALLOW (only while still authorized)
 *  - dialer/screening role revoked,
 *    screening permission lost, or
 *    this app's screening component is
 *    not the eligible holder           -> NO RESPONSE (Telecom proceeds)
 *  - role revoked mid-lookup           -> NO RESPONSE (never reject)
 *  - deadline reached (inclusive)      -> respond ALLOW
 *
 * Component eligibility is supplied by the platform layer: on API 35 the
 * system reports the current screening app via
 * TelecomManager.ACTION_DEFAULT_CALL_SCREENING_APP_CHANGED with
 * EXTRA_DEFAULT_CALL_SCREENING_APP_COMPONENT_NAME /
 * EXTRA_IS_DEFAULT_CALL_SCREENING_APP (public SDK constants).
 */

/** Immutable role snapshot; [takenAtMs] lets the coordinator detect staleness. */
data class RoleSnapshot(
    val takenAtMs: Long,
    val sdkInt: Int,
    val roleAvailable: Boolean,
    val roleHeld: Boolean,
    val ownComponentEligible: Boolean,
    /**
     * Whether the screening permission is currently granted. Defaults to
     * `true` so existing call sites/tests that predate the WORK517 gate stay
     * source-compatible; a production snapshot must supply the real value.
     */
    val screeningPermissionGranted: Boolean = true,
)

fun interface RoleSnapshotSource {
    fun snapshot(nowMs: Long): RoleSnapshot
}

sealed interface ScreeningOutcome {
    /** Respond allow: the call rings. */
    data object Allow : ScreeningOutcome

    /** Do not answer: Telecom proceeds with the call (fail open). */
    data object NoResponse : ScreeningOutcome

    data class SilentReject(val reason: RejectReason) : ScreeningOutcome
    data class Reject(val reason: RejectReason) : ScreeningOutcome
}

class ScreeningCoordinator(
    private val snapshots: RoleSnapshotSource,
    private val config: ScreeningConfig,
    private val clockMs: () -> Long,
    private val snapshotTtlMs: Long = DEFAULT_SNAPSHOT_TTL_MS,
    private val budgetMs: Long = ScreeningEvaluator.DEFAULT_BUDGET_MS,
) {

    fun onIncomingCall(call: IncomingCall): ScreeningOutcome {
        val start = clockMs()
        val before = snapshots.snapshot(start)

        // Unsupported OS: fail open.
        if (before.sdkInt < ScreeningRoleOptIn.MIN_SDK) return ScreeningOutcome.Allow

        // Revocation, permission loss or ineligible component: never respond.
        // Role loss outranks staleness: no API call may follow it.
        if (!before.roleAvailable || !before.roleHeld || !before.ownComponentEligible ||
            !before.screeningPermissionGranted) {
            return ScreeningOutcome.NoResponse
        }

        // Stale snapshot (still authorized): fail open rather than act on
        // outdated state.
        if (start - before.takenAtMs > snapshotTtlMs) return ScreeningOutcome.Allow

        val decision = ScreeningRules.decide(call, config)

        // Revocation may happen while the lookup runs: recheck and fail open.
        val afterNow = clockMs()
        val after = snapshots.snapshot(afterNow)

        // WORK517 ordering: role loss, permission loss or ineligible component
        // always wins - no API call may follow it, even if the snapshot is also
        // stale (both fail open; NoResponse is the lawful one).
        if (!after.roleAvailable || !after.roleHeld || !after.ownComponentEligible ||
            !after.screeningPermissionGranted) {
            return ScreeningOutcome.NoResponse
        }

        // Still authorized but stale: fail open ALLOW instead of rejecting
        // with outdated role state.
        if (afterNow - after.takenAtMs > snapshotTtlMs) return ScreeningOutcome.Allow

        // Inclusive deadline: reaching the budget fails open.
        if (afterNow - start >= budgetMs) return ScreeningOutcome.Allow

        return when (decision) {
            ScreeningDecision.AllowRing -> ScreeningOutcome.Allow
            is ScreeningDecision.SilentReject -> ScreeningOutcome.SilentReject(decision.reason)
            is ScreeningDecision.Reject -> ScreeningOutcome.Reject(decision.reason)
            ScreeningDecision.Abandon -> ScreeningOutcome.NoResponse
        }
    }

    companion object {
        const val DEFAULT_SNAPSHOT_TTL_MS: Long = 5_000L
    }
}

/**
 * Immutable identity of one call lifecycle. A recycled callId gets a new generation,
 * and [epoch] identifies the process/session that issued it, so a token from a dead
 * process can never match a recreated one (generations restart per instance).
 */
data class CallToken(val callId: String, val generation: Long, val epoch: String = "")

/**
 * Sends at most one Telecom response per call generation and retains state
 * only for the call lifecycle (WORK541 horizon, generation-safe in WORK563).
 *
 *  - [beginCall] opens a lifecycle and returns an immutable [CallToken]; a
 *    recycled callId can only be opened again after the previous token ended,
 *    and always receives a new generation;
 *  - [dispatch] is lawful only for the exact current token, once, and before
 *    its optional deadline. A late result from an older generation (e.g. a
 *    slow contact lookup that finishes after the call ended or the id was
 *    recycled) is refused - it can never reject a newer saved call;
 *  - [endCall] closes only the matching generation, so a stale end cannot
 *    destroy a newer call;
 *  - [ScreeningOutcome.NoResponse] sends nothing and leaves the call awaiting;
 *  - state is dropped on endCall: memory is bounded by active calls.
 */
class ResponseDispatcher(private val clockMs: () -> Long = { 0L }) {

    private data class ActiveCall(
        val token: CallToken,
        val deadlineMs: Long?,
        var replied: Boolean,
    )

    private var nextGeneration: Long = 0
    private val epoch: String = java.util.UUID.randomUUID().toString()
    private val active = mutableMapOf<String, ActiveCall>()

    /** Epoch of this dispatcher instance (independent-check evidence). */
    internal fun epochId(): String = epoch

    /** Opens a call lifecycle. Returns null when the id is already active. */
    @Synchronized
    fun beginCall(callId: String, deadlineMs: Long? = null): CallToken? {
        if (active.containsKey(callId)) return null
        val token = CallToken(callId, ++nextGeneration, epoch)
        active[callId] = ActiveCall(token, deadlineMs, replied = false)
        return token
    }

    @Synchronized
    fun dispatch(token: CallToken, outcome: ScreeningOutcome, respond: (ScreeningOutcome) -> Unit): Boolean {
        if (outcome == ScreeningOutcome.NoResponse) return false
        val call = active[token.callId] ?: return false             // ended/unknown: refuse replay
        if (call.token.epoch != token.epoch) return false             // token from another process/session
        if (call.token.generation != token.generation) return false // stale generation (recycled id)
        if (call.replied) return false                               // one response per generation
        if (call.deadlineMs != null && clockMs() >= call.deadlineMs) return false // late result: fail open
        call.replied = true
        respond(outcome)
        return true
    }

    /** Closes the lifecycle only when [token] is still the current generation. */
    @Synchronized
    fun endCall(token: CallToken): Boolean {
        val call = active[token.callId] ?: return false
        if (call.token.epoch != token.epoch) return false
        if (call.token.generation != token.generation) return false
        active.remove(token.callId)
        return true
    }

    /** Retained entries (memory bound evidence). */
    @Synchronized
    fun retainedCount(): Int = active.size

    @Synchronized
    fun activeCallIds(): Set<String> = active.keys.toSet()
}
