package org.evensteven.phone.service

/**
 * Issue #532: per-call bookkeeping for an optimistic video toggle that is
 * waiting for the engine's verdict.
 *
 * The engine rejection callback
 * ([org.evensteven.phone.sip.VoipEngineListener.onSipVideoUpgradeRejected])
 * carries only the call key and a reason text - no attempt token - so a late
 * rejection cannot be matched to the attempt that caused it. This tracker
 * therefore keeps one monotonic sequence per call and accepts a rejection
 * only while it still belongs to the newest attempt:
 *
 *  - a rejection after call end is ignored: [clear] removed the attempt, so
 *    nothing is consumed and no sequence entry is reinserted;
 *  - a duplicate rejection is ignored: the attempt is consumed exactly once;
 *  - a rejection that does not belong to an upgrade attempt (turning video
 *    off, declining a remote offer) is ignored;
 *  - a stale rejection after a newer toggle remains ambiguous only when the
 *    newer attempt also expects a verdict and is still in flight. The
 *    callback cannot distinguish those two attempts, so the older rejection
 *    can consume the newer attempt. It still restores the newer attempt's
 *    captured flag (never an invented state), at most losing that attempt's
 *    own later verdict and emitting one extra notice. Everything else is
 *    attributed safely because every new attempt bumps the sequence.
 *
 * The captured pre-toggle flag is deliberately kept after a successful
 * optimistic commit until the engine's verdict (or call end): the
 * StreamsRunning/End verdict arrives asynchronously after the commit and
 * still has to restore it.
 */
class SipVideoToggleTracker {

    private data class Attempt(
        val seq: Long,
        val capturedLocalVideo: Boolean,
        val expectsVerdict: Boolean
    )

    private val attempts = HashMap<String, Attempt>()
    private val latestSeq = HashMap<String, Long>()

    /**
     * Arm a new attempt and return its sequence token. [expectsVerdict] is
     * true only when the engine may reject it (a video upgrade was requested:
     * [SipCallTransitions.ToggleVideoResult.nextEnabled] or an accepted remote
     * upgrade).
     */
    fun begin(callId: String, capturedLocalVideo: Boolean, expectsVerdict: Boolean): Long {
        val seq = (latestSeq[callId] ?: 0L) + 1L
        latestSeq[callId] = seq
        attempts[callId] = Attempt(seq, capturedLocalVideo, expectsVerdict)
        return seq
    }

    /** True while no newer attempt has superseded [seq]. */
    fun isCurrent(callId: String, seq: Long): Boolean = latestSeq[callId] == seq

    /**
     * The engine call returned and the optimistic snapshot was committed (or
     * was skipped because a synchronous rejection already reverted it). An
     * attempt that owes no verdict is resolved here; an upgrade attempt keeps
     * its capture for the asynchronous verdict or [clear].
     */
    fun commit(callId: String, seq: Long) {
        val attempt = attempts[callId] ?: return
        if (attempt.seq != seq) return
        if (!attempt.expectsVerdict) {
            attempts.remove(callId)
            latestSeq.remove(callId)
        }
    }

    /**
     * Consume one engine rejection. Returns the captured pre-toggle local
     * flag for the first rejection of the newest upgrade attempt, or null
     * when the rejection must be ignored (duplicate, after call end, or not
     * an upgrade attempt).
     */
    fun consumeRejection(callId: String): Boolean? {
        val attempt = attempts[callId] ?: return null
        if (!attempt.expectsVerdict) return null
        attempts.remove(callId)
        // Invalidate the in-flight optimistic commit of this attempt: when the
        // rejection ran synchronously inside the engine call, the caller must
        // not overwrite the revert afterwards.
        latestSeq[callId] = attempt.seq + 1L
        return attempt.capturedLocalVideo
    }

    /** Call end/replacement: drop everything for [callId]. */
    fun clear(callId: String) {
        attempts.remove(callId)
        latestSeq.remove(callId)
    }

    /** Test/diagnostic view: an attempt is still awaiting a verdict or commit. */
    fun isPending(callId: String): Boolean = attempts.containsKey(callId)
}
