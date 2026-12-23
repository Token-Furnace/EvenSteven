package org.evensteven.phone.screening

/**
 * Coordinates screening policy with the current role and permission state.
 *
 * Fail-open contract for incoming calls:
 *  - unsupported OS (< SDK 29)          -> respond ALLOW
 *  - stale role snapshot               -> respond ALLOW (only while still authorized)
 *  - role reported unavailable but held -> screening still runs: Samsung
 *    reports isRoleAvailable=false even for a held/grantable
 *    CALL_SCREENING role (device evidence), so availability is
 *    deliberately NOT gated here - held is authoritative for our app and
 *    availability remains snapshot data for UI decisions. Held, own-
 *    component eligibility and screening permission stay gated below.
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

sealed interface ScreeningOutcome {
    /** Respond allow: the call rings. */
    data object Allow : ScreeningOutcome

    /** Texts Warn list action applied after every gate: deliver normally AND warn once. */
    data class AllowWithWarn(val listName: String? = null) : ScreeningOutcome

    /** Do not answer: Telecom proceeds with the call (fail open). */
    data object NoResponse : ScreeningOutcome

    /** The call is not refused; it rings or stays silent as [action] says. */
    data class Apply(val action: CallAction, val reason: RejectReason) : ScreeningOutcome

    data class SilentReject(val reason: RejectReason) : ScreeningOutcome
    data class Reject(val reason: RejectReason) : ScreeningOutcome
}

/** Why the call was refused or silenced, or null when it rings. */
val ScreeningOutcome.blockReason: RejectReason?
    get() = when (this) {
        is ScreeningOutcome.SilentReject -> reason
        is ScreeningOutcome.Reject -> reason
        is ScreeningOutcome.Apply -> reason.takeIf { action.isSilent }
        ScreeningOutcome.Allow, ScreeningOutcome.NoResponse -> null
        is ScreeningOutcome.AllowWithWarn -> null
    }

class ScreeningCoordinator(
    private val snapshots: RoleSnapshotSource,
    private val configProvider: () -> ScreeningConfig,
    private val clockMs: () -> Long,
    private val snapshotTtlMs: Long = DEFAULT_SNAPSHOT_TTL_MS,
    private val budgetMs: Long = ScreeningEvaluator.DEFAULT_BUDGET_MS,
) {

    /**
     * [simLines] are the SIMs the call may be on, see [ScreeningActions.possibleSimLines].
     * [onMatch] gets the matched rules when screening may act on this call, so
     * the in-call service can apply the choice of the actual SIM.
     */
    fun onIncomingCall(
        call: IncomingCall,
        simLines: Collection<String> = emptyList(),
        onMatch: (CallMatch) -> Unit = {},
    ): ScreeningOutcome {
        val start = clockMs()
        val before = snapshots.snapshot(start)

        // Unsupported OS: fail open.
        if (before.sdkInt < ScreeningRoleOptIn.MIN_SDK) return ScreeningOutcome.Allow

        // Revocation, permission loss or ineligible component: never respond.
        // Role loss outranks staleness: no API call may follow it.
        // Availability is deliberately not gated (see class doc): a held
        // role on a device reporting it unavailable still screens.
        if (!before.roleHeld || !before.ownComponentEligible ||
            !before.screeningPermissionGranted) {
            return ScreeningOutcome.NoResponse
        }

        // Stale snapshot (still authorized): fail open rather than act on
        // outdated state.
        if (start - before.takenAtMs > snapshotTtlMs) return ScreeningOutcome.Allow

        val config = configProvider()
        val match = ScreeningRules.match(call, config)
        val decision = ScreeningRules.decide(match, config.actions, config.actions.possibleSimLines(simLines))

        // Revocation may happen while the lookup runs: recheck and fail open.
        val afterNow = clockMs()
        val after = snapshots.snapshot(afterNow)

        // Role loss, permission loss or ineligible component
        // always wins - no API call may follow it, even if the snapshot is also
        // stale (both fail open; NoResponse is the lawful one).
        // Availability flips mid-lookup likewise never block (see class doc).
        if (!after.roleHeld || !after.ownComponentEligible ||
            !after.screeningPermissionGranted) {
            return ScreeningOutcome.NoResponse
        }

        // Still authorized but stale: fail open ALLOW instead of rejecting
        // with outdated role state.
        if (afterNow - after.takenAtMs > snapshotTtlMs) return ScreeningOutcome.Allow

        // Inclusive deadline: reaching the budget fails open.
        if (afterNow - start >= budgetMs) return ScreeningOutcome.Allow

        onMatch(match)
        return when (decision) {
            ScreeningDecision.AllowRing -> ScreeningOutcome.Allow
            is ScreeningDecision.Apply -> ScreeningOutcome.Apply(decision.action, decision.reason)
            is ScreeningDecision.SilentReject -> ScreeningOutcome.SilentReject(decision.reason)
            is ScreeningDecision.Reject -> ScreeningOutcome.Reject(decision.reason)
            ScreeningDecision.Abandon -> ScreeningOutcome.NoResponse
            is ScreeningDecision.AllowWarn -> ScreeningOutcome.AllowWithWarn(decision.listName)
        }
    }

    /** The SIM of a call became known after [onIncomingCall] found [match]. */
    fun decideForSim(match: CallMatch, line: String): ScreeningDecision =
        ScreeningRules.decide(match, configProvider().actions, listOf(line))

    /** Decides about a SIP call. The app answers SIP itself, so Android's screening role plays no part. */
    fun decideSip(call: IncomingCall, line: String): ScreeningDecision =
        ScreeningRules.decide(call, configProvider(), listOf(line))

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
 * only for the call lifecycle.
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
 *
 * Production note (issue #35): the Android screening service does not use
 * this dispatcher. It guarantees at-most-one response structurally instead -
 * a single respond site in `onScreenCall`, an early return that sends
 * nothing for the non-incoming direction guard, and a fail-open catch that
 * substitutes one ALLOW response. Ring-wait fix (cellular lane): at that
 * service boundary an INCOMING NoResponse outcome is now converted to one
 * prompt ALLOW (Telecom binds the default dialer regardless of the
 * CALL_SCREENING role, and silence cost its 5s screening timeout); this
 * dispatcher's own NoResponse-sends-nothing contract and the coordinator
 * gates above are unchanged. This class is exercised by
 * the screening-core unit tests as evidence for the exactly-once contract;
 * do not read its test coverage as coverage of the production service path.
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
