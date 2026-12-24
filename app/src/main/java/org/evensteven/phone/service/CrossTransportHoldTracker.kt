package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase

/**
 * Coordinator-owned pending cross-transport holds (#449, #462 review follow-up).
 *
 * The coordinator must never act on the second transport before the first
 * leg's hold is CONFIRMED, and a contingent outgoing dial must be rolled back
 * when the hold it depended on expires unconfirmed. This tracker mirrors
 * [PendingHoldRequests] semantics for those continuations: register before
 * issuing the hold, act only on an observed confirmation, expire after
 * [CONFIRM_TIMEOUT_MS] (the same 5 s window as inbound holds), and drop
 * late/duplicate signals once a registration is gone.
 *
 * Pure and clock-seamed like [PendingHoldRequests] / [PendingSipOutgoing] so
 * coordinator-level swap and failure paths are host-testable; the coordinator
 * supplies real confirmations/expiries and executes the returned actions.
 * Timeout scheduling stays with the coordinator (see `scheduleHoldTimeout`).
 *
 * Invariants:
 *  - a registration is consumed exactly once, by whichever resolves first:
 *    confirmation, expiry, snapshot-vanish, call end, or explicit cancel;
 *  - a late confirmation after expiry is a no-op (no resurrection, no toggle);
 *  - signals are scoped to the tracked call ids: an unrelated leg's signal
 *    never completes or cancels another leg's pending continuation.
 */
internal class CrossTransportHoldTracker(private val elapsedMs: () -> Long) {

    companion object {
        /** Same confirm window as inbound holds ([PendingHoldRequests]). */
        const val CONFIRM_TIMEOUT_MS = PendingHoldRequests.CONFIRM_TIMEOUT_MS
    }

    enum class Kind {
        /** Swap, SIP primary: confirmed SIP hold -> toggle cellular. */
        SIP_HOLD_THEN_CELLULAR_TOGGLE,

        /** Swap, cellular primary: observed cellular ON_HOLD -> resume SIP. */
        CELLULAR_HOLD_THEN_SIP_RESUME,

        /**
         * Outgoing cellular dial contingent on a SIP hold. Confirmation
         * clears the contingency; expiry (or a confirmed resume) rolls the
         * placed cellular dial back.
         */
        SIP_HOLD_FOR_CELLULAR_DIAL,

        /**
         * #1056 Swap, SIP+SIP: confirmed hold of the tracked SIP leg
         * ([sipCallId]) -> resume the other SIP leg
         * ([secondarySipCallId]). Expiry aborts silently (legs unchanged).
         */
        SIP_HOLD_THEN_SIP_RESUME,

        /**
         * Outgoing SIP dial contingent on a cellular hold. Observed ON_HOLD
         * clears the contingency; expiry cancels the SIP dial and restores
         * the cellular baseline.
         */
        CELLULAR_HOLD_FOR_SIP_DIAL
    }

    enum class ActionKind {
        TOGGLE_CELLULAR,
        RESUME_SIP,
        RESUME_OTHER_SIP,
        ROLLBACK_CELLULAR_DIAL,
        CANCEL_SIP_OUTGOING
    }

    /**
     * One coordinator action produced by a confirmation/expiry. Ids carry the
     * tracked legs; baselines identify pre-existing legs that rollback must
     * never touch (e.g. a cellular leg that predates the contingent dial).
     */
    data class Action(
        val kind: ActionKind,
        val sipCallId: String? = null,
        val cellularCallId: String? = null,
        val baselineCellularCallId: String? = null,
        val baselineSipCallId: String? = null,
        val secondarySipCallId: String? = null
    )

    private data class Pending(
        val token: Long,
        val kind: Kind,
        val sipCallId: String?,
        val cellularCallId: String?,
        val baselineCellularCallId: String?,
        val baselineSipCallId: String?,
        /** #1056: the other SIP leg to resume once [sipCallId] is held. */
        val secondarySipCallId: String? = null,
        val startedAtMs: Long
    )

    private val pending = ArrayList<Pending>()
    private var nextToken = 0L

    /**
     * Registers a contingent continuation and returns its token. Re-registering
     * the same kind+legs while still pending returns the existing token with
     * its original clock (a double-tap must neither double-toggle nor extend
     * the deadline indefinitely).
     */
    fun register(
        kind: Kind,
        sipCallId: String?,
        cellularCallId: String?,
        baselineCellularCallId: String? = null,
        baselineSipCallId: String? = null,
        secondarySipCallId: String? = null
    ): Long {
        pending.firstOrNull {
            it.kind == kind && it.sipCallId == sipCallId && it.cellularCallId == cellularCallId &&
                it.secondarySipCallId == secondarySipCallId
        }?.let { return it.token }
        val token = ++nextToken
        pending += Pending(
            token = token,
            kind = kind,
            sipCallId = sipCallId,
            cellularCallId = cellularCallId,
            baselineCellularCallId = baselineCellularCallId,
            baselineSipCallId = baselineSipCallId,
            secondarySipCallId = secondarySipCallId,
            startedAtMs = elapsedMs()
        )
        return token
    }

    fun isPending(token: Long): Boolean = pending.any { it.token == token }

    /** True while any continuation of [kind] is armed (e.g. a SIP-SIP swap in flight). */
    fun hasPendingKind(kind: Kind): Boolean = pending.any { it.kind == kind }

    /**
     * A SIM call rings or is being placed: a swap of two SIP calls still waiting for
     * its hold must not resume the other SIP call beside it. Both then stay held.
     */
    fun cancelSipSwaps() {
        pending.removeAll { it.kind == Kind.SIP_HOLD_THEN_SIP_RESUME }
    }

    /** Explicit cancel (e.g. the hold issue was refused synchronously). */
    fun cancel(token: Long) {
        pending.removeAll { it.token == token }
    }

    /**
     * A confirmed SIP local hold/resume for [sipCallId]. The coordinator feeds
     * BOTH confirmation paths here: the async signal in `onSipLocalHoldChanged`
     * and the reentrant `ConfirmedWhileInFlight` settlement in `runHoldIssue`
     * (#462 caveat: the reentrant path previously bypassed the continuation).
     */
    fun onSipHoldConfirmed(sipCallId: String, hold: Boolean): List<Action> {
        val matched = pending.filter { it.sipCallId == sipCallId && it.kind.isSipKeyed() }
        if (matched.isEmpty()) return emptyList()
        pending.removeAll(matched.toSet())
        return matched.mapNotNull { entry ->
            when (entry.kind) {
                Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE ->
                    if (hold) entry.toggleCellular() else null
                Kind.SIP_HOLD_THEN_SIP_RESUME ->
                    if (hold) entry.resumeOtherSip() else null
                Kind.SIP_HOLD_FOR_CELLULAR_DIAL ->
                    if (hold) null else entry.rollbackCellularDial()
                // #1056: confirmed hold of the tracked leg resumes the
                // other SIP leg (executor revalidates via setSipHold).
                Kind.SIP_HOLD_THEN_SIP_RESUME ->
                    if (hold) {
                        entry.secondarySipCallId?.let { resumeId ->
                            Action(ActionKind.RESUME_SIP, sipCallId = resumeId)
                        }
                    } else {
                        null
                    }
                else -> null
            }
        }
    }

    /**
     * The tracked SIP hold expired unconfirmed (inbound rollback/uncertain in
     * `resolveHoldExpiry`). Swap continuations abort silently (the other leg
     * stays untouched); contingent cellular dials roll back.
     */
    fun onSipHoldExpired(sipCallId: String): List<Action> {
        val matched = pending.filter { it.sipCallId == sipCallId && it.kind.isSipKeyed() }
        if (matched.isEmpty()) return emptyList()
        pending.removeAll(matched.toSet())
        return matched.mapNotNull { entry ->
            if (entry.kind == Kind.SIP_HOLD_FOR_CELLULAR_DIAL) entry.rollbackCellularDial() else null
        }
    }

    /**
     * A cellular snapshot emission. Observed ON_HOLD for the tracked cellular
     * leg is the confirmation Telecom-side holds offer; the tracked leg
     * vanishing clears swap/outgoing contingencies without acting on the
     * other transport (the coordinator's auto-resume-on-end policy is separate).
     */
    fun onCellularSnapshot(cellularCallId: String?, phase: CallPhase?): List<Action> {
        // Outgoing-cellular continuations are registered BEFORE the dial
        // exists, so this is where their tracked leg id is learned. Binding is
        // one-shot: a later replacement primary never retargets the rollback.
        bindOutgoingCellularDial(cellularCallId, phase)
        // A SIP-primary swap continuation targets ONE cellular leg. If that
        // leg ended or was replaced (observed primary is null or another id),
        // the continuation is moot: drop it so a later SIP confirmation can
        // never toggle an unrelated cellular call. The executor revalidates
        // the target again at toggle time.
        val retargeted = pending.filter { entry ->
            entry.kind == Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE &&
                entry.cellularCallId != null &&
                entry.cellularCallId != cellularCallId
        }
        if (retargeted.isNotEmpty()) pending.removeAll(retargeted.toSet())
        val matched = pending.filter { entry ->
            entry.kind.isCellularKeyed() &&
                (entry.cellularCallId == cellularCallId ||
                    (cellularCallId == null && entry.cellularCallId != null))
        }
        if (matched.isEmpty()) return emptyList()
        val confirmed = phase == CallPhase.ON_HOLD
        val toConsume = matched.filter { entry ->
            confirmed && entry.cellularCallId == cellularCallId || cellularCallId == null
        }
        if (toConsume.isEmpty()) return emptyList()
        pending.removeAll(toConsume.toSet())
        if (!confirmed) return emptyList()
        return toConsume.mapNotNull { entry ->
            if (entry.kind == Kind.CELLULAR_HOLD_THEN_SIP_RESUME) {
                entry.sipCallId?.let { sipId ->
                    Action(ActionKind.RESUME_SIP, sipCallId = sipId, cellularCallId = entry.cellularCallId)
                }
            } else {
                null
            }
        }
    }

    /**
     * Expires [token] once [CONFIRM_TIMEOUT_MS] has elapsed since registration,
     * returning its rollback/abort actions (abort = no action). Returns an
     * empty list when the registration is gone or not yet due; the coordinator
     * re-feeds the current cellular snapshot before expiring so a raced
     * ON_HOLD observation still counts as confirmation.
     */
    fun expireIfTimedOut(token: Long, nowMs: Long): List<Action> {
        val entry = pending.firstOrNull { it.token == token } ?: return emptyList()
        if (nowMs - entry.startedAtMs < CONFIRM_TIMEOUT_MS) return emptyList()
        pending.remove(entry)
        return when (entry.kind) {
            Kind.SIP_HOLD_FOR_CELLULAR_DIAL -> listOf(entry.rollbackCellularDial())
            Kind.CELLULAR_HOLD_FOR_SIP_DIAL -> listOf(
                Action(
                    kind = ActionKind.CANCEL_SIP_OUTGOING,
                    cellularCallId = entry.cellularCallId,
                    baselineSipCallId = entry.baselineSipCallId
                )
            )
            Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE,
            Kind.SIP_HOLD_THEN_SIP_RESUME,
            Kind.CELLULAR_HOLD_THEN_SIP_RESUME -> emptyList()
        }
    }

    /** The tracked SIP leg ended: drop its continuations without acting. */
    fun onSipCallEnded(sipCallId: String) {
        pending.removeAll { it.sipCallId == sipCallId || it.secondarySipCallId == sipCallId }
    }

    /**
     * Binds a contingent cellular dial to the leg it actually placed.
     * Registration precedes `TelecomManager.placeCall`, so the id is unknown
     * then; the first observed non-baseline primary in an outgoing phase is
     * that leg. Only DIALING/CONNECTING qualify: a ringing or answered
     * unrelated call must never be mistaken for the contingent dial. Once
     * bound the id is frozen, so rollback can only ever target the original
     * leg (a replacement makes the executor skip instead).
     */
    private fun bindOutgoingCellularDial(observedId: String?, phase: CallPhase?) {
        if (observedId == null) return
        if (phase != CallPhase.DIALING && phase != CallPhase.CONNECTING) return
        val index = pending.indexOfFirst {
            it.kind == Kind.SIP_HOLD_FOR_CELLULAR_DIAL &&
                it.cellularCallId == null &&
                observedId != it.baselineCellularCallId
        }
        if (index >= 0) pending[index] = pending[index].copy(cellularCallId = observedId)
    }

    private fun Kind.isSipKeyed(): Boolean =
        this == Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE || this == Kind.SIP_HOLD_FOR_CELLULAR_DIAL ||
            this == Kind.SIP_HOLD_THEN_SIP_RESUME

    private fun Kind.isCellularKeyed(): Boolean =
        this == Kind.CELLULAR_HOLD_THEN_SIP_RESUME || this == Kind.CELLULAR_HOLD_FOR_SIP_DIAL

    private fun Pending.toggleCellular(): Action = Action(
        kind = ActionKind.TOGGLE_CELLULAR,
        sipCallId = sipCallId,
        cellularCallId = cellularCallId
    )

    private fun Pending.resumeOtherSip(): Action = Action(
        kind = ActionKind.RESUME_OTHER_SIP,
        sipCallId = sipCallId,
        secondarySipCallId = secondarySipCallId
    )

    private fun Pending.rollbackCellularDial(): Action = Action(
        kind = ActionKind.ROLLBACK_CELLULAR_DIAL,
        sipCallId = sipCallId,
        cellularCallId = cellularCallId,
        baselineCellularCallId = baselineCellularCallId
    )
}
