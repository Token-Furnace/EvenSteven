package org.evensteven.phone.messaging

import org.evensteven.counterjoin.CounterJoinProgress
import org.evensteven.counterjoin.CounterJoinSequencer
import org.evensteven.phone.model.VoipMessageStatus

/** Status and detail of the single row of a long text (#747); [kOfM] is the "k of m sent" line. */
fun counterJoinRow(
    progress: CounterJoinProgress,
    kOfM: String,
    pacerRefused: () -> String,
    engineRefused: () -> String,
): Pair<VoipMessageStatus, String> {
    fun words(reason: String) = listOf(kOfM, reason).filter { it.isNotBlank() }.joinToString(" — ")
    return when (progress) {
        // SENDING = a piece is with the engine, QUEUED = between pieces. After a process death this
        // decides between UNKNOWN and FAILED (SipMessageOutcomePolicy.afterRestart).
        is CounterJoinProgress.InProgress ->
            (if (progress.pieceLeaving) VoipMessageStatus.SENDING else VoipMessageStatus.QUEUED) to kOfM
        is CounterJoinProgress.Sent -> VoipMessageStatus.SENT to ""
        is CounterJoinProgress.NotConfirmed -> VoipMessageStatus.UNKNOWN to kOfM
        is CounterJoinProgress.Failed -> when (progress.reason) {
            // A real final response (RFC 3261 section 21.4 to 21.6) stays a refusal with its words.
            CounterJoinSequencer.StopReason.PieceRefused -> VoipMessageStatus.REJECTED to words(progress.detail)
            // #864: nothing at all was handed over only when no piece was accepted.
            CounterJoinSequencer.StopReason.Offline ->
                VoipMessageStatus.FAILED to if (progress.kSent == 0) ProviderSendAttempts.OFFLINE else kOfM
            CounterJoinSequencer.StopReason.PacerRefused -> VoipMessageStatus.FAILED to words(pacerRefused())
            CounterJoinSequencer.StopReason.EngineRefused -> VoipMessageStatus.FAILED to words(engineRefused())
            CounterJoinSequencer.StopReason.PieceFailed -> VoipMessageStatus.FAILED to words(progress.detail)
            // The sender reports this as NotConfirmed; never offer a resend if it gets here.
            CounterJoinSequencer.StopReason.Unanswered -> VoipMessageStatus.UNKNOWN to kOfM
        }
    }
}
