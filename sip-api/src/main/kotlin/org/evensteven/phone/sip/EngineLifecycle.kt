package org.evensteven.phone.sip

/**
 * Pure engine lifecycle contract (issue #46, fix A).
 *
 * No Android imports, no construction: this is the state table both
 * engines and the coordinator read, in the style of [EngineSelection].
 * It changes no behavior on its own; [SipEngine.shutdown] and the
 * engine implementations are the enforcement points.
 *
 * One-shot contract: an engine instance is created, runs, and is then
 * terminally closed. There is no same-instance restart and no
 * CLOSED -> anything path. "Start fresh" after disposal always means
 * constructing a NEW instance (via the coordinator's factory), never
 * reviving the closed one.
 *
 * Required lifecycle:
 * - CREATED -> RUNNING on the first account sync.
 * - RUNNING -> CLOSED on shutdown; CLOSED is terminal.
 * - `removeAll` (the account reset) is legal only in RUNNING and
 *   stays RUNNING: it is not a shutdown and must never be treated
 *   as one (calls, native core and registrations have separate rules).
 * - Background/foreground transitions are NOT lifecycle transitions:
 *   an engine keeps receiving calls while backgrounded.
 */
enum class EngineLifecycleState {
    CREATED,
    RUNNING,
    CLOSED,
}

/** Operation categories the lifecycle table governs. */
enum class EngineLifecycleOp {
    /** Account sync; the first sync moves CREATED -> RUNNING. */
    SYNC_ACCOUNTS,

    /** Account reset (`removeAll`); legal only in RUNNING, stays RUNNING. */
    REMOVE_ALL,

    /** Terminal close ([SipEngine.shutdown]); idempotent in CLOSED. */
    SHUTDOWN,

    /** Call operations needing a live account/call (dial, answer, hangup, hold...). */
    CALL_OPS,

    /** Native-originated callbacks forwarded to the listener (registration, call, message, log). */
    REGISTRATION_CALLBACKS,

    /** Port-direct queries/controls not tied to a call (codecs, routes, mute, video windows). */
    PORT_DIRECT_OPS,
}

object EngineLifecycle {

    /**
     * True only for an actual state change:
     * CREATED -> RUNNING, CREATED -> CLOSED, RUNNING -> CLOSED.
     * Self-pairs are not transitions (idempotent shutdown in CLOSED is
     * an allowed op, see [allowsOp], not a transition), and CLOSED is
     * terminal: nothing leaves it.
     */
    fun canTransition(from: EngineLifecycleState, to: EngineLifecycleState): Boolean =
        (from == EngineLifecycleState.CREATED &&
            (to == EngineLifecycleState.RUNNING || to == EngineLifecycleState.CLOSED)) ||
            (from == EngineLifecycleState.RUNNING && to == EngineLifecycleState.CLOSED)

    /**
     * Whether [op] may be performed in [state].
     *
     * CLOSED refuses everything except [EngineLifecycleOp.SHUTDOWN],
     * which stays allowed so a repeat shutdown is idempotent-true.
     * [EngineLifecycleOp.REMOVE_ALL] is RUNNING-only.
     */
    fun allowsOp(state: EngineLifecycleState, op: EngineLifecycleOp): Boolean =
        when (op) {
            EngineLifecycleOp.SYNC_ACCOUNTS ->
                state == EngineLifecycleState.CREATED || state == EngineLifecycleState.RUNNING

            EngineLifecycleOp.REMOVE_ALL ->
                state == EngineLifecycleState.RUNNING

            EngineLifecycleOp.SHUTDOWN -> true

            EngineLifecycleOp.CALL_OPS,
            EngineLifecycleOp.REGISTRATION_CALLBACKS ->
                state == EngineLifecycleState.RUNNING

            EngineLifecycleOp.PORT_DIRECT_OPS ->
                state == EngineLifecycleState.CREATED || state == EngineLifecycleState.RUNNING
        }

    /**
     * State after [op] in [state], or null when [allowsOp] refuses it.
     * Allowed non-transitioning ops return [state] unchanged
     * (removeAll in RUNNING stays RUNNING; sync in RUNNING stays RUNNING).
     */
    fun afterOp(state: EngineLifecycleState, op: EngineLifecycleOp): EngineLifecycleState? {
        if (!allowsOp(state, op)) return null
        return when (op) {
            EngineLifecycleOp.SYNC_ACCOUNTS -> EngineLifecycleState.RUNNING
            EngineLifecycleOp.SHUTDOWN -> EngineLifecycleState.CLOSED
            else -> state
        }
    }
}
