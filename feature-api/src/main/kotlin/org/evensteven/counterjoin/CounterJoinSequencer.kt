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
    }

    /**
     * Begin a send run of [pieces] (counter bodies, m = pieces.size).
     * Returns the first step. Refused-before-start outcomes are signalled by
     * [beginRefused].
     */
    fun begin(pieces: List<String>): Step = throw IllegalStateException("pace-logic")

    /** eng.sendSipMessage returned null for piece [pieceIndex] (1-based). */
    fun engineRefusedPiece(pieceIndex: Int): Step = throw IllegalStateException("pace-logic")

    /** The engine dispatched piece [pieceIndex] with [messageId]. */
    fun pieceDispatched(pieceIndex: Int, messageId: String): Step = throw IllegalStateException("pace-logic")

    /** onSipMessageStateChanged(messageId, status, errorDetail) for a piece of this run. */
    fun onStatus(messageId: String, status: CjStatus, errorDetail: String): Step =
        throw IllegalStateException("pace-logic")

    /** The unanswered timer for [messageId] fired. */
    fun unansweredTimeout(messageId: String): Step = throw IllegalStateException("pace-logic")

    /** Spacing timer fired: ready to send next piece. */
    fun spacingElapsed(): Step = throw IllegalStateException("pace-logic")

    /**
     * User retry: resends the WHOLE message - a new run, all pieces again.
     * Single-piece retry is refused (never single pieces); automatic retry
     * does not exist (no step performs it).
     */
    fun retryWholeMessage(): Step = throw IllegalStateException("pace-logic")

    fun singlePieceRetryRequest(pieceIndex: Int): Step = throw IllegalStateException("pace-logic")

    /** k of m sent accounting at stop. */
    fun stoppedKOfM(): Pair<Int, Int> = throw IllegalStateException("pace-logic")
}

enum class CjStatus { QUEUED, SENDING, SENT, DELIVERED, FAILED, RECEIVED, UNKNOWN }
