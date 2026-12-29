package org.evensteven.counterjoin

/**
 * Sequencing state machine for counter-join piece sends (tracking #747).
 *
 * Spec line 11 rules 1-2 + brief rule 8, engine-neutral, pure logic over
 * messageIds/statuses: pieces in order one at a time, next only after the
 * previous got its final SIP answer (terminal status SENT / DELIVERED /
 * FAILED), spacing S between final answer of piece k and send of piece k+1,
 * stop on refused (engine null) / unanswered (timeout) / FAILED piece,
 * failure state "k of m sent" with k = pieces that got their final answer
 * before the stop, retry resends the WHOLE message (new run, all pieces
 * again), never single pieces, never automatic. UNKNOWN status is
 * unanswered (fail-closed VoipMessageStatus comment): never enables a
 * verbatim resend, treated as unanswered/stopped.
 *
 * Wiring contract (all timing lives in the wiring, this is pure logic):
 * - [begin] returns SendNext(1, 0): send piece 1 immediately, after your
 *   pacer budget check.
 * - [pieceDispatched] returns AwaitFinalAnswer: arm your unanswered timer
 *   (CounterJoinSender's confirmTimeoutMs).
 * - A final SENT/DELIVERED answer of piece k < m is recorded and returns
 *   Idle; the wiring's spacing timer (CounterJoinPaceConfig.spacingMs) then
 *   fires [spacingElapsed], which returns SendNext(k+1, spacingMs) once S has
 *   elapsed on the injected clock (early calls return Idle and do not
 *   advance). An early call can never release a piece before S.
 * - [pacerRefused] is the wiring's stop path when its pacer refuses the
 *   budget for the next piece before it is sent.
 * - After a Stopped step the run is terminal; only the user-initiated
 *   [retryWholeMessage] sends again (a NEW run, all pieces). There is no
 *   automatic retry: no method or timer performs a resend by itself.
 */
class CounterJoinSequencer(
    private val clockMs: () -> Long,
) {

    sealed class Step {
        data object Idle : Step()
        data class AwaitFinalAnswer(val messageId: String, val pieceIndex: Int) : Step()
        data class SendNext(val pieceIndex: Int, val delayMs: Long) : Step()
        data class Stopped(val kSent: Int, val m: Int, val reason: StopReason) : Step()
    }

    sealed class StopReason {
        data object EngineRefused : StopReason()
        data object PieceFailed : StopReason()
        data object Unanswered : StopReason()
        data object PacerRefused : StopReason()
        data object PieceRefused : StopReason()
        data object Offline : StopReason()
    }

    private sealed class Phase {
        data object Idle : Phase()
        data class ReadyToSend(val pieceIndex: Int) : Phase()
        data class Awaiting(val messageId: String, val pieceIndex: Int) : Phase()
        data class Spacing(val nextPiece: Int) : Phase()
        data class Halted(val kSent: Int, val reason: StopReason) : Phase()
        data object Complete : Phase()
    }

    private var pieces: List<String> = emptyList()
    private var phase: Phase = Phase.Idle
    private var kSent: Int = 0
    private var spacingStartedAtMs: Long = 0

    /**
     * Begin a send run of [pieces] (counter bodies, m = pieces.size).
     * Returns the first step. Refused-before-start outcomes are signalled by
     * [beginRefused]. A zero-piece list starts no run (Idle): there is no
     * piece 1 to send.
     */
    fun begin(pieces: List<String>): Step = synchronized(this) {
        this.pieces = pieces.toList()
        kSent = 0
        if (this.pieces.isEmpty()) {
            phase = Phase.Idle
            Step.Idle
        } else {
            phase = Phase.ReadyToSend(1)
            Step.SendNext(pieceIndex = 1, delayMs = 0)
        }
    }

    /** eng.sendSipMessage returned null for piece [pieceIndex] (1-based). */
    fun engineRefusedPiece(pieceIndex: Int): Step = synchronized(this) {
        phase = Phase.Halted(kSent, StopReason.EngineRefused)
        Step.Stopped(kSent, pieces.size, StopReason.EngineRefused)
    }

    /** The phone had no network before piece k was handed over; it was not sent. */
    fun offlineBeforePiece(): Step = synchronized(this) {
        phase = Phase.Halted(kSent, StopReason.Offline)
        Step.Stopped(kSent, pieces.size, StopReason.Offline)
    }

    /**
     * Added helper (REPORT): the wiring's pacer refused the budget for the
     * next piece BEFORE it was sent; piece k was not sent. [kSent] is the
     * wiring's count of successful pieces so far. Stops the run.
     */
    fun pacerRefused(kSent: Int): Step = synchronized(this) {
        this.kSent = kSent.coerceIn(0, pieces.size)
        phase = Phase.Halted(this.kSent, StopReason.PacerRefused)
        Step.Stopped(this.kSent, pieces.size, StopReason.PacerRefused)
    }

    /** The engine dispatched piece [pieceIndex] with [messageId]. */
    fun pieceDispatched(pieceIndex: Int, messageId: String): Step = synchronized(this) {
        if (phase is Phase.ReadyToSend || phase is Phase.Spacing || phase is Phase.Awaiting) {
            phase = Phase.Awaiting(messageId, pieceIndex)
            Step.AwaitFinalAnswer(messageId, pieceIndex)
        } else {
            // No active run phase (never begun / stopped / complete): do not
            // track the dispatch; its late statuses stay unknown and are ignored.
            Step.Idle
        }
    }

    /** onSipMessageStateChanged(messageId, status, errorDetail) for a piece of this run. */
    fun onStatus(messageId: String, status: CjStatus, errorDetail: String): Step = synchronized(this) {
        val awaiting = phase as? Phase.Awaiting
        if (awaiting == null || awaiting.messageId != messageId) {
            // Unknown/stale messageId (or no run awaiting): ignored for sequencing.
            return@synchronized Step.Idle
        }
        when (status) {
            CjStatus.QUEUED, CjStatus.SENDING, CjStatus.RECEIVED ->
                // Non-terminal: ignored for sequencing (wiring updates its repo anyway).
                Step.Idle
            CjStatus.SENT, CjStatus.DELIVERED -> {
                if (awaiting.pieceIndex !in 1..pieces.size) {
                    Step.Idle
                } else {
                    kSent++
                    if (awaiting.pieceIndex == pieces.size) {
                        // Every piece got its successful final answer: the run
                        // completes, no stop step, no next piece.
                        phase = Phase.Complete
                        Step.Idle
                    } else {
                        phase = Phase.Spacing(awaiting.pieceIndex + 1)
                        spacingStartedAtMs = clockMs()
                        // Check DISAGREE fix: the SendNext carrying
                        // delayMs == spacingMs is the direct consequence of the
                        // successful final answer (wiring arms the spacing
                        // timer; spacingElapsed() releases with delayMs = 0).
                        Step.SendNext(awaiting.pieceIndex + 1, CounterJoinPaceConfig.spacingMs)
                    }
                }
            }
            CjStatus.FAILED -> {
                // The FAILED piece is not counted in kSent.
                phase = Phase.Halted(kSent, StopReason.PieceFailed)
                Step.Stopped(kSent, pieces.size, StopReason.PieceFailed)
            }
            CjStatus.REJECTED -> {
                // A final refusal by the server (RFC 3428 section 7); not counted in kSent.
                phase = Phase.Halted(kSent, StopReason.PieceRefused)
                Step.Stopped(kSent, pieces.size, StopReason.PieceRefused)
            }
            CjStatus.UNKNOWN -> {
                // Fail-closed (VoipMessageStatus comment): UNKNOWN is
                // unanswered/stopped, never a verbatim resend.
                phase = Phase.Halted(kSent, StopReason.Unanswered)
                Step.Stopped(kSent, pieces.size, StopReason.Unanswered)
            }
        }
    }

    /** The unanswered timer for [messageId] fired. */
    fun unansweredTimeout(messageId: String): Step = synchronized(this) {
        val awaiting = phase as? Phase.Awaiting
        if (awaiting != null && awaiting.messageId == messageId) {
            phase = Phase.Halted(kSent, StopReason.Unanswered)
            Step.Stopped(kSent, pieces.size, StopReason.Unanswered)
        } else {
            // Stale timer (already answered, unknown id, run over): ignore.
            Step.Idle
        }
    }

    /**
     * Spacing timer fired: ready to send next piece. Releases SendNext(k+1,
     * spacingMs) once S has elapsed on the injected clock since the final
     * answer of piece k; an early or out-of-phase call returns Idle and does
     * not advance (the next piece is never released before S).
     */
    fun spacingElapsed(): Step = synchronized(this) {
        val spacing = phase as? Phase.Spacing ?: return@synchronized Step.Idle
        val spacingMs = CounterJoinPaceConfig.spacingMs
        if (clockMs() - spacingStartedAtMs < spacingMs) {
            Step.Idle
        } else {
            phase = Phase.ReadyToSend(spacing.nextPiece)
            // Timer already fired after S: release now with delayMs = 0 (the
            // delayMs == spacingMs step was already returned by onStatus).
            Step.SendNext(spacing.nextPiece, 0)
        }
    }

    /**
     * User retry: resends the WHOLE message - a new run, all pieces again.
     * Single-piece retry is refused (never single pieces); automatic retry
     * does not exist (no step performs it). Only allowed from a terminal
     * phase (stopped or completed); mid-run it is ignored (Idle) so an
     * in-flight piece can never be double-sent.
     */
    fun retryWholeMessage(): Step = synchronized(this) {
        val terminal = phase is Phase.Halted || phase is Phase.Complete
        if (pieces.isEmpty() || !terminal) {
            Step.Idle
        } else {
            kSent = 0
            phase = Phase.ReadyToSend(1)
            Step.SendNext(pieceIndex = 1, delayMs = 0)
        }
    }

    /**
     * Refused, never performed: single-piece resends do not exist. Returns
     * Idle (no send will happen) and leaves the run untouched. Chosen over a
     * Stopped step because StopReason has no refusal variant and Idle cannot
     * misreport a stop reason or the k-of-m accounting.
     */
    fun singlePieceRetryRequest(pieceIndex: Int): Step = synchronized(this) {
        Step.Idle
    }

    /** k of m sent accounting at stop. */
    fun stoppedKOfM(): Pair<Int, Int> = synchronized(this) {
        kSent to pieces.size
    }

    /**
     * Added helper (REPORT): true once every piece of the current run got its
     * successful final answer (SENT/DELIVERED). Completion is not a Stopped
     * step: the run simply ends with Idle from the last piece's final answer.
     */
    fun isComplete(): Boolean = synchronized(this) {
        phase is Phase.Complete
    }

    /**
     * Added helper (skeleton KDoc): a run refused before the first piece went
     * out (e.g. over-cap plan refusal - the refusal reason itself is owned by
     * the split seam). Nothing was sent: k of m = 0 of m.
     */
    fun beginRefused(): Step = synchronized(this) {
        kSent = 0
        phase = Phase.Halted(0, StopReason.EngineRefused)
        Step.Stopped(0, pieces.size, StopReason.EngineRefused)
    }
}

enum class CjStatus { QUEUED, SENDING, SENT, DELIVERED, FAILED, RECEIVED, UNKNOWN, REJECTED }
