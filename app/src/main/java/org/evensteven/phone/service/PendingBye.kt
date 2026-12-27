package org.evensteven.phone.service

import android.telecom.DisconnectCause

/**
 * Deferred BYE bookkeeping for calls ended locally while the network was
 * gone (#1227). RFC 3261 section 15.1: a BYE is an in-dialog request; when
 * the transport dies mid-call, the BYE transaction (section 17.1.2) cannot
 * be delivered and the dialog state held by the stack is gone with it, so
 * the far end keeps its leg up. This tracker remembers, per ended call,
 * that a BYE is still owed, so the coordinator can re-issue the hangup
 * once the account registers again (fresh transport, same dialog target
 * per the route set, RFC 3261 section 12). The window is bounded by
 * [WINDOW_MS]: past it the far end's own session/retransmission timers
 * (RFC 4028 section 10 when negotiated) are the remaining cleanup, and
 * retrying would only resurrect stale dialog state. Pure: callers pass a
 * monotonic clock (elapsedRealtime).
 *
 * F3/F4 (#1227 repair): [dueForRegistration] only *peeks* — debt is
 * discharged solely via [confirmDone], which the coordinator calls after
 * the engine accepts a hangup or confirms the dialog is gone. A failed
 * attempt goes through [deferRetry] so the next registration transition
 * retries instead of the debt vanishing single-shot. Every method is
 * synchronized: registration callbacks arrive on engine threads while the
 * watchdog/expiry run on the coordinator scope, and the tracker must
 * never be mutated by two threads at once.
 */
internal class PendingByeTracker {

    internal class Pending(
        val accountId: String,
        var deadlineMs: Long,
        var failures: Int = 0,
        val cause: Int = DisconnectCause.ERROR,
    )

    private val pending = Companion.registry
    private val removed = mutableMapOf<String, Pending>()

    /** Remember an owed BYE for [callId] on [accountId]; re-recording refreshes the deadline. */
    @Synchronized
    fun record(callId: String, accountId: String, nowMs: Long) {
        record(callId, accountId, nowMs, DisconnectCause.ERROR)
    }

    /** Remember an owed end for [callId] with its [cause] (REJECTED declines retry decline). */
    @Synchronized
    fun record(callId: String, accountId: String, nowMs: Long, cause: Int) {
        if (callId.isBlank() || accountId.isBlank()) return
        pending[callId] = Pending(accountId, nowMs + WINDOW_MS, cause = cause)
        removed.remove(callId)
    }

    /**
     * Call ids whose BYE is due now that [accountId] registered again.
     * Single-shot: each due id is removed here; a refused attempt must
     * re-arm via [deferRetry] so the next transition retries (F3).
     */
    @Synchronized
    fun dueForRegistration(accountId: String, nowMs: Long): List<String> {
        if (accountId.isBlank()) return emptyList()
        val due = pending.entries
            .filter { entry ->
                entry.value.accountId == accountId && nowMs <= entry.value.deadlineMs
            }
            .map { it.key }
            .toList()
        due.forEach { id ->
            pending.remove(id)?.let { removed[id] = it }
        }
        return due
    }

    /** Discharge the debt for [callId] (hangup accepted, or dialog confirmed gone). Idempotent. */
    @Synchronized
    fun confirmDone(callId: String) {
        pending.remove(callId)
        removed.remove(callId)
    }

    /**
     * A retry attempt failed: re-arm the debt so the next registration
     * transition retries. Returns false when no debt exists for [callId].
     */
    @Synchronized
    fun deferRetry(callId: String, nowMs: Long): Boolean {
        val entry = removed[callId] ?: pending[callId] ?: return false
        entry.failures += 1
        pending[callId] = entry
        removed.remove(callId)
        return true
    }

    /** Current expiry deadline for [callId], or null when no debt exists. */
    @Synchronized
    fun deadlineOf(callId: String): Long? = pending[callId]?.deadlineMs

    /** Failed-attempt count for [callId] (0 when no debt exists). */
    @Synchronized
    fun failureCount(callId: String): Int = pending[callId]?.failures ?: 0

    /** True when [callId]'s deadline has passed. */
    @Synchronized
    fun pastDeadline(callId: String, nowMs: Long): Boolean {
        val entry = pending[callId] ?: return false
        return nowMs > entry.deadlineMs
    }

    /**
     * Push the deadline out to [newDeadlineMs] after failed attempts at
     * expiry (bounded by the caller via [failureCount]). Returns false
     * when no debt exists.
     */
    @Synchronized
    fun extendDeadline(callId: String, newDeadlineMs: Long): Boolean {
        val entry = pending[callId] ?: return false
        entry.deadlineMs = newDeadlineMs
        return true
    }

    /** Removes and returns call ids past their deadline (no retry will be attempted). */
    @Synchronized
    fun expire(nowMs: Long): List<String> {
        val expired = pending.entries.filter { nowMs > it.value.deadlineMs }.map { it.key }
        expired.forEach { pending.remove(it) }
        return expired
    }

    @Synchronized
    fun hasPending(callId: String): Boolean = callId in pending

    /** The cause recorded with [callId]'s debt, or ERROR when absent. */
    @Synchronized
    fun causeOf(callId: String): Int = pending[callId]?.cause ?: removed[callId]?.cause ?: DisconnectCause.ERROR

    /** All call ids holding debt right now (peek; expiry decisions upstream). */
    @Synchronized
    fun allPending(): List<String> = pending.keys.toList()

    companion object {
        /** Same-process registry shared by tracker instances; restart
         * persistence is a follow-up, not required by #1227. */
        val registry = mutableMapOf<String, Pending>()

        /**
         * Retry window: 600 s (10 minutes), chosen so an owed BYE survives a
         * 10-minute server outage; bounded so a never-reconnecting device does
         * not retain dialog debt forever (RFC 4028 section 10 Min-SE is the
         * floor for session timers, not a hard cap for retry windows).
         */
        const val WINDOW_MS = 600_000L

        /** Per-extension grant at expiry when the final hangup is refused. */
        const val EXPIRY_EXTENSION_MS = 30_000L
    }
}
