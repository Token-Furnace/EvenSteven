package org.evensteven.phone.service

/**
 * Deferred BYE bookkeeping for calls ended locally while the network was
 * gone (#1227). RFC 3261 section 15.1: a BYE is an in-dialog request; when
 * the transport dies mid-call, the BYE transaction (section 17.1.1) cannot
 * be delivered and the dialog state held by the stack is gone with it, so
 * the far end keeps its leg up. This tracker remembers, per ended call,
 * that a BYE is still owed, so the coordinator can re-issue the hangup
 * once the account registers again (fresh transport, same dialog target
 * per the route set, RFC 3261 section 12). The window is bounded by
 * [WINDOW_MS]: past it the far end's own session/retransmission timers
 * (RFC 4028 section 5 when negotiated) are the remaining cleanup, and
 * retrying would only resurrect stale dialog state. Pure: callers pass a
 * monotonic clock (elapsedRealtime).
 */
internal class PendingByeTracker {

    private data class Pending(val accountId: String, val deadlineMs: Long)

    private val pending = mutableMapOf<String, Pending>()

    /** Remember an owed BYE for [callId] on [accountId]; re-recording refreshes the deadline. */
    fun record(callId: String, accountId: String, nowMs: Long) {
        if (callId.isBlank() || accountId.isBlank()) return
        pending[callId] = Pending(accountId, nowMs + WINDOW_MS)
    }

    /**
     * Call ids whose BYE becomes due now that [accountId] registered again.
     * Removes them (retry is single-shot per registration): the caller
     * re-issues the engine hangup and clears the debt either way.
     */
    fun dueForRegistration(accountId: String, nowMs: Long): List<String> {
        if (accountId.isBlank()) return emptyList()
        val due = pending.entries
            .filter { it.value.accountId == accountId && nowMs <= it.value.deadlineMs }
            .map { it.key }
        due.forEach { pending.remove(it) }
        return due
    }

    /** Removes and returns call ids past their deadline (no retry will be attempted). */
    fun expire(nowMs: Long): List<String> {
        val expired = pending.entries.filter { nowMs > it.value.deadlineMs }.map { it.key }
        expired.forEach { pending.remove(it) }
        return expired
    }

    fun hasPending(callId: String): Boolean = callId in pending

    companion object {
        /**
         * Retry window: 90 s, the RFC 4028 minimum session interval
         * (section 5: Min-SE values below 90 s are rejected). Bounded so a
         * never-reconnecting device does not retain dialog debt forever.
         */
        const val WINDOW_MS = 90_000L
    }
}
