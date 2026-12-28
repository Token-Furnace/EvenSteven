package org.evensteven.phone.sip

/**
 * #1449: a SIP provider can reflect a sender's own outgoing MESSAGE back to
 * the sender as a separate inbound message — From containing the sender's own
 * URI, body equal to the outgoing text, distinct from any IMDN notification
 * that follows. An independent SIP2SIP client observed the same reflection,
 * so the fault is how reflected messages are handled, not one provider quirk.
 *
 * The app must not file such a copy as an incoming message: it would create a
 * separate conversation with the local account showing the sent text as
 * incoming, before the peer's reply (which may be delayed by tens of seconds)
 * and the extra row survives a restart. Real messages to oneself, legitimate
 * repeated texts and ordinary peer replies keep working.
 *
 * The gate correlates direction and account — the arrival claims this line's
 * own identity as From and its body matches one of this account's own recent
 * outgoing texts to somebody else — and never filters by body or time alone:
 * identity, account, direction and recency all have to agree. Ambiguous
 * history (the same body also sent to this very line) keeps the arrival:
 * a real message to oneself is never dropped (avoid silent loss). Old sends
 * past the echo window and failed sends never match.
 *
 * Pure and engine-neutral: the engine feeds the From identity of the arrival,
 * the account's own identity, the ledger of its own outgoing texts and the
 * clock; the ledger keeps field names only in logs, never content.
 */
object SipSelfCopyPolicy {

    /** One own outgoing text the engine dispatched, kept briefly for echo matching. */
    data class OutgoingRef(
        val accountId: String,
        /** True when the user targeted this very line: a real message to oneself. */
        val toSelf: Boolean,
        val body: String,
        val sentAtMs: Long,
        /** Dispatch identity: equal twins of one send stay distinguishable. */
        val dispatchId: Long = 0L,
    )

    /**
     * How long a dispatched text may still be reflected back. The lab pair saw
     * the copy within seconds of sending, long before a deliberately delayed
     * peer reply; this window only bounds stale ledger noise.
     */
    const val ECHO_WINDOW_MS = 120_000L

    /**
     * True when the arrival is a reflected copy of one of our own outgoing
     * texts: it claims our own identity as From (exact user, domain ignoring
     * case, both present), and within the echo window its body matches an
     * outgoing text this account sent to somebody else — with no same-body
     * send to this very line in the window, which would make the arrival a
     * real message to oneself instead. The engine stamps refs and the gate
     * with monotonic time, and a ref stamped in the future (wall-clock
     * rollback) never matches.
     */
    fun isReflectedSelfCopy(
        ledger: List<OutgoingRef>,
        accountId: String,
        body: String,
        fromUser: String?,
        fromDomain: String?,
        ownUser: String?,
        ownDomain: String?,
        nowMs: Long,
    ): Boolean {
        if (fromUser.isNullOrBlank() || ownUser.isNullOrBlank()) return false
        if (fromUser != ownUser) return false
        if (ownDomain.isNullOrBlank()) return false
        if (fromDomain == null || !fromDomain.equals(ownDomain, ignoreCase = true)) return false
        if (body.isBlank()) return false
        val windowStart = nowMs - ECHO_WINDOW_MS
        val sameBody = ledger.filter { ref ->
            ref.accountId == accountId && ref.body == body &&
                ref.sentAtMs <= nowMs && ref.sentAtMs >= windowStart
        }
        if (sameBody.none { !it.toSelf }) return false
        // Mixed history for this body: the line itself was also sent this very
        // text inside the window. The arrival may be that real self-message, so
        // it is kept — never a silent loss.
        if (sameBody.any { it.toSelf }) return false
        return true
    }
}
