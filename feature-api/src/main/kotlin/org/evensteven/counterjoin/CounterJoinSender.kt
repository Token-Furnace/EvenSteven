package org.evensteven.counterjoin

/** One long text on its way out: [rowId] is the single stored row that shows its outcome. */
data class CounterJoinRequest(
    val rowId: String,
    val accountId: String,
    val target: String,
    val recipient: String,
)

/** What the row of a long text must show. [kSent] pieces of [m] were accepted by the server. */
sealed interface CounterJoinProgress {
    val kSent: Int
    val m: Int

    /** Still going. [pieceLeaving] is reported BEFORE each piece is handed to the engine. */
    data class InProgress(override val kSent: Int, override val m: Int, val pieceLeaving: Boolean) :
        CounterJoinProgress

    data class Sent(override val m: Int) : CounterJoinProgress {
        override val kSent: Int get() = m
    }

    /** At least one piece certainly did not leave or was refused: the text is not complete. */
    data class Failed(
        override val kSent: Int,
        override val m: Int,
        val reason: CounterJoinSequencer.StopReason,
        val detail: String,
    ) : CounterJoinProgress

    /** A piece that left has no answer: the server may have it. Never resend it. */
    data class NotConfirmed(override val kSent: Int, override val m: Int) : CounterJoinProgress
}

/**
 * Runs the sends of "(n/m)" pieces (#747) around the pure [CounterJoinSequencer].
 *
 * - One piece at a time; the next only after the final answer to the previous
 *   one (RFC 3428 section 8: a UAC MUST NOT have more than one outstanding
 *   MESSAGE transaction to the same URI outside a dialog) plus the spacing.
 * - One text at a time per line and recipient: pieces carry no message id, so
 *   two texts with the same m would be joined wrongly when they interleave.
 * - Nothing here resends anything. A stopped text stays stopped.
 *
 * Thread-safe: engine callbacks arrive on engine threads. The lock is never
 * held while calling the engine or [report].
 */
class CounterJoinSender(
    private val clockMs: () -> Long,
    private val pacer: CounterJoinPacer,
    private val confirmTimeoutMs: Long,
    private val schedule: (delayMs: Long, action: () -> Unit) -> Unit,
    /** Hands one piece to the engine; its message id, or null when refused. */
    private val sendPiece: (CounterJoinRequest, String) -> String?,
    private val report: (rowId: String, CounterJoinProgress) -> Unit,
    /** A verdict held during a dispatch that turned out not to be for one of our pieces. */
    private val unclaimedStatus: (messageId: String, CjStatus, detail: String) -> Unit,
    /** True only when the phone certainly has no network; then nothing is handed to the engine. */
    private val offline: () -> Boolean = { false },
) {
    private class Run(val request: CounterJoinRequest, val pieces: List<String>, val sequencer: CounterJoinSequencer) {
        val key = request.accountId to request.recipient
        /** The piece with no answer yet, and how many were accepted before it. */
        var unanswered: Pair<String, Int>? = null
    }

    private val lock = Any()
    private val queues = HashMap<Pair<String, String>, ArrayDeque<Run>>()
    private val early = LinkedHashMap<String, Pair<CjStatus, String>>()
    private var dispatching = 0

    // Finished pieces stay known so that a late or repeated verdict is ours; bounded.
    private val runsByMessageId = object : LinkedHashMap<String, Run>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Run>?): Boolean = size > MAX_KNOWN_PIECES
    }

    fun start(request: CounterJoinRequest, pieces: List<String>) {
        require(pieces.isNotEmpty())
        val run = Run(request, pieces, CounterJoinSequencer(clockMs))
        run.sequencer.begin(pieces)
        val first = synchronized(lock) {
            val queue = queues.getOrPut(run.key) { ArrayDeque() }
            queue.addLast(run)
            queue.size == 1
        }
        if (first) dispatch(run, 1)
    }

    /** True when [messageId] is a piece (or is held until the running dispatch knows its id). */
    fun onStatus(messageId: String, status: CjStatus, detail: String): Boolean {
        val run = synchronized(lock) {
            val known = runsByMessageId[messageId]
            if (known == null) {
                if (dispatching == 0) return false
                // The answer can beat the return of sendPiece. First final verdict wins.
                if (status.isFinal && messageId !in early) early[messageId] = status to detail
                return true
            }
            known
        }
        settle(run, messageId, status, detail)
        return true
    }

    private fun dispatch(run: Run, piece: Int) {
        val m = run.pieces.size
        val kSent = run.sequencer.stoppedKOfM().first
        if (offline()) {
            stopped(run, run.sequencer.offlineBeforePiece(), "", null)
            return
        }
        if (pacer.tryConsume(run.request.accountId, run.request.recipient) is CounterJoinPacer.Verdict.Refused) {
            stopped(run, run.sequencer.pacerRefused(kSent), "", null)
            return
        }
        report(run.request.rowId, CounterJoinProgress.InProgress(kSent, m, pieceLeaving = true))
        synchronized(lock) { dispatching++ }
        var id: String? = null
        var thrown: Exception? = null
        var mine: Pair<CjStatus, String>? = null
        var others = emptyList<Pair<String, Pair<CjStatus, String>>>()
        try {
            id = sendPiece(run.request, run.pieces[piece - 1])
        } catch (e: Exception) {
            // Nobody knows whether the piece left: same outcome as no answer.
            thrown = e
            id = "thrown:${run.request.rowId}:$piece"
        } finally {
            synchronized(lock) {
                dispatching--
                if (id != null) {
                    run.sequencer.pieceDispatched(piece, id)
                    runsByMessageId[id] = run
                    mine = early.remove(id)
                }
                if (dispatching == 0) {
                    others = early.toList()
                    early.clear()
                }
            }
        }
        others.forEach { (otherId, verdict) -> unclaimedStatus(otherId, verdict.first, verdict.second) }
        val sentId = id
        if (sentId == null) {
            stopped(run, run.sequencer.engineRefusedPiece(piece), "", null)
            return
        }
        val failure = thrown
        if (failure != null) {
            stopped(run, run.sequencer.unansweredTimeout(sentId), failure.javaClass.simpleName, sentId)
            return
        }
        val answered = mine
        if (answered != null) {
            settle(run, sentId, answered.first, answered.second)
        } else {
            schedule(confirmTimeoutMs) {
                stopped(run, run.sequencer.unansweredTimeout(sentId), "", sentId)
            }
        }
    }

    private fun settle(run: Run, messageId: String, status: CjStatus, detail: String) {
        if (!status.isFinal) return
        val m = run.pieces.size
        // A late real answer to a piece that was given up on still counts (RFC 3428 section 7).
        val late = synchronized(lock) {
            run.unanswered?.takeIf { it.first == messageId && status != CjStatus.UNKNOWN }
                ?.also { run.unanswered = null }
        }
        if (late != null) {
            val kSent = late.second
            val progress = when (status) {
                CjStatus.REJECTED ->
                    CounterJoinProgress.Failed(kSent, m, CounterJoinSequencer.StopReason.PieceRefused, detail)
                CjStatus.FAILED ->
                    CounterJoinProgress.Failed(kSent, m, CounterJoinSequencer.StopReason.PieceFailed, detail)
                // Accepted late: complete only if it was the last piece; else the rest never left.
                else -> if (kSent == m - 1) CounterJoinProgress.Sent(m) else null
            }
            if (progress != null) report(run.request.rowId, progress)
            return
        }
        val wasComplete = run.sequencer.isComplete()
        when (val step = run.sequencer.onStatus(messageId, status, detail)) {
            is CounterJoinSequencer.Step.SendNext -> {
                report(run.request.rowId, CounterJoinProgress.InProgress(step.pieceIndex - 1, m, false))
                releaseNext(run, step.delayMs)
            }
            is CounterJoinSequencer.Step.Stopped -> stopped(run, step, detail, messageId)
            else -> if (!wasComplete && run.sequencer.isComplete()) finish(run, CounterJoinProgress.Sent(m))
        }
    }

    private fun releaseNext(run: Run, delayMs: Long) {
        schedule(delayMs) {
            val step = run.sequencer.spacingElapsed()
            if (step is CounterJoinSequencer.Step.SendNext) {
                dispatch(run, step.pieceIndex)
            } else {
                // The timer fired a moment before the clock reached the spacing.
                releaseNext(run, EARLY_TIMER_RETRY_MS)
            }
        }
    }

    private fun stopped(run: Run, step: CounterJoinSequencer.Step, detail: String, messageId: String?) {
        if (step !is CounterJoinSequencer.Step.Stopped) return
        // No answer is not "not sent", for any piece: the server may have it (RFC 3261 section 8.1.3.1).
        if (step.reason == CounterJoinSequencer.StopReason.Unanswered) {
            synchronized(lock) { run.unanswered = messageId?.let { it to step.kSent } }
            finish(run, CounterJoinProgress.NotConfirmed(step.kSent, step.m))
        } else {
            finish(run, CounterJoinProgress.Failed(step.kSent, step.m, step.reason, detail))
        }
    }

    private fun finish(run: Run, progress: CounterJoinProgress) {
        val next = synchronized(lock) {
            // Two verdicts for the last piece on two threads may both get here:
            // only the first ends the run, or the next text would start twice.
            val queue = queues[run.key]
            if (queue == null || !queue.remove(run)) return
            queue.firstOrNull().also { if (it == null) queues.remove(run.key) }
        }
        report(run.request.rowId, progress)
        if (next != null) schedule(CounterJoinPaceConfig.spacingMs) { dispatch(next, 1) }
    }

    private val CjStatus.isFinal: Boolean
        get() = this == CjStatus.SENT || this == CjStatus.DELIVERED || this == CjStatus.FAILED || this == CjStatus.UNKNOWN || this == CjStatus.REJECTED

    private companion object {
        const val MAX_KNOWN_PIECES = 512
        const val EARLY_TIMER_RETRY_MS = 50L
    }
}
