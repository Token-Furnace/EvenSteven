package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.messaging.ProviderSendAttempts

/**
 * Honest outcome rules for an outgoing SIP MESSAGE.
 *
 * A SIP 2xx final response only proves the SIP server accepted the message;
 * it never proves delivery to the recipient. The app must never present an
 * unconfirmed outcome as [VoipMessageStatus.SENT], and must never let a late
 * or duplicate engine event rewrite a settled outcome.
 *
 * First terminal wins: [VoipMessageStatus.SENT], [VoipMessageStatus.DELIVERED]
 * and [VoipMessageStatus.FAILED] are settled and are never overwritten.
 * [VoipMessageStatus.RECEIVED] (an incoming message) is likewise never changed
 * by an outgoing-message outcome.
 */
object SipMessageOutcomePolicy {

    /** One engine/deadline fact about an outgoing SIP MESSAGE. */
    sealed interface Outcome {
        /** The engine saw a 2xx final response for the MESSAGE transaction. */
        data object Accepted : Outcome

        /** The engine saw a final error; [detail] is its SIP code/phrase text. */
        data class Failed(val detail: String) : Outcome

        /** The provider refused the message; [detail] is its own words, byte for byte. */
        data class Refused(val detail: String) : Outcome

        /** No verdict arrived (deadline expired, or the app restarted). */
        data object NotConfirmed : Outcome
    }

    data class Update(val status: VoipMessageStatus, val errorDetail: String)

    /**
     * The status update to apply, or null when the outcome must not change
     * anything (already settled, irrelevant status, or duplicate event).
     *
     * Pure and total: never throws for any [VoipMessageStatus] value, and never
     * returns [Update] with [VoipMessageStatus.SENT] for
     * [Outcome.Failed] or [Outcome.NotConfirmed].
     */
    fun decide(current: VoipMessageStatus, outcome: Outcome): Update? =
        decideCore(current, outcome)

    /**
     * #864 offline case. Two facts: [offlineAtHandoff], captured when this try was
     * given to the engine, and [offlineNow], read when its result arrives.
     * "Not sent, no network" needs both. Online at hand-off and offline now means
     * the server may have the text (408 is made by the phone's own transaction
     * timer, RFC 3261 section 17.1.2.2 and 8.1.3.1), so the outcome is UNKNOWN and
     * no resend is offered. An answer from the server always keeps its words.
     */
    fun decideOffline(
        current: VoipMessageStatus,
        outcome: Outcome,
        offlineAtHandoff: Boolean,
        offlineNow: Boolean,
    ): Update? {
        val unanswered = when (outcome) {
            is Outcome.Failed -> outcome.detail
            is Outcome.Refused -> outcome.detail.takeIf(NO_ANSWER::containsMatchIn)
            else -> null
        }
        if (!offlineNow || unanswered == null || current !in PENDING) return decideCore(current, outcome)
        return if (offlineAtHandoff) Update(VoipMessageStatus.FAILED, offlineDetail(unanswered))
        else decideCore(current, Outcome.NotConfirmed)
    }

    private val PENDING = setOf(VoipMessageStatus.QUEUED, VoipMessageStatus.SENDING, VoipMessageStatus.UNKNOWN)

    /** A code or phrase the phone made itself: transaction timeout or a broken connection. */
    private val NO_ANSWER = Regex("""^(?:SIP(?:/2\.0)?\s+)?408(?:\s|$)|\bio error\b""", RegexOption.IGNORE_CASE)

    private fun offlineDetail(detail: String): String =
        if (SIP_408_IN_TEXT.containsMatchIn(detail)) ProviderSendAttempts.OFFLINE_408 else ProviderSendAttempts.OFFLINE

    private val SIP_408_IN_TEXT = Regex("""(?:^|[\s—])(?:SIP(?:/2\.0)?\s+)?408(?:\s|$)""", RegexOption.IGNORE_CASE)

    private fun decideCore(current: VoipMessageStatus, outcome: Outcome): Update? =
        when (outcome) {
            is Outcome.Accepted -> when (current) {
                VoipMessageStatus.QUEUED,
                VoipMessageStatus.SENDING,
                VoipMessageStatus.UNKNOWN -> Update(VoipMessageStatus.SENT, "")
                else -> null
            }
            is Outcome.Failed -> when (current) {
                VoipMessageStatus.QUEUED,
                VoipMessageStatus.SENDING,
                VoipMessageStatus.UNKNOWN -> Update(VoipMessageStatus.FAILED, outcome.detail)
                else -> null
            }
            is Outcome.Refused -> when (current) {
                VoipMessageStatus.QUEUED,
                VoipMessageStatus.SENDING,
                VoipMessageStatus.UNKNOWN -> Update(VoipMessageStatus.REJECTED, outcome.detail)
                // Owner ruling (#757): a refusal that arrives after 'accepted' turns
                // the text into Rejected with the provider's words; a text must never
                // look sent when the provider said no. Only a real 'delivered' report
                // from the receiving side is final.
                VoipMessageStatus.SENT -> Update(VoipMessageStatus.REJECTED, outcome.detail)
                // A settled rejection keeps its words: a later wordful report onto a
                // blank REJECTED promotes the provider's words; a wordless duplicate
                // stays null so stored words are never erased (#757).
                VoipMessageStatus.REJECTED -> if (outcome.detail.isNotBlank()) Update(VoipMessageStatus.REJECTED, outcome.detail) else null
                // A provider refusal is definitive: other settled states are never
                // rewritten by a later or out-of-order report, and never turns SENT.
                else -> null
            }
            is Outcome.NotConfirmed -> when (current) {
                VoipMessageStatus.QUEUED,
                VoipMessageStatus.SENDING -> Update(VoipMessageStatus.UNKNOWN, "")
                else -> null
            }
        }

    /** Row id prefix of a long text sent as "(n/m)" pieces (#747): one row for all pieces. */
    const val PIECES_ROW_PREFIX = "cj:"

    /**
     * Progress of a pieces row. QUEUED (pieces left to send) and SENDING (last
     * piece handed over) may move on; UNKNOWN only to a real verdict; a settled
     * row never changes.
     */
    fun decidePieces(
        current: VoipMessageStatus,
        next: VoipMessageStatus,
        detail: String,
        offlineConfirmed: Boolean = false,
        piecesSent: Int? = null,
    ): Update? {
        if (offlineConfirmed && piecesSent == 0 && current in PENDING && next == VoipMessageStatus.FAILED) {
            return Update(VoipMessageStatus.FAILED, offlineDetail(detail))
        }
        return when (current) {
            VoipMessageStatus.QUEUED, VoipMessageStatus.SENDING -> Update(next, detail)
            VoipMessageStatus.UNKNOWN ->
                if (next == VoipMessageStatus.SENT || next == VoipMessageStatus.FAILED) Update(next, detail) else null
            // Owner ruling (#757): a refusal after accepted turns the pieces row Rejected with words.
            VoipMessageStatus.SENT -> if (next == VoipMessageStatus.REJECTED && detail.isNotBlank()) Update(VoipMessageStatus.REJECTED, detail) else null
            // A settled blank REJECTED pieces row still takes the provider's words (#757).
            VoipMessageStatus.REJECTED -> if (next == VoipMessageStatus.REJECTED && detail.isNotBlank()) Update(VoipMessageStatus.REJECTED, detail) else null
            else -> null
        }
    }

    /**
     * An unfinished row at process start. A pieces row still QUEUED certainly
     * has unsent pieces: FAILED with its "k of m sent". Everything else may
     * have reached the server: UNKNOWN.
     */
    fun afterRestart(id: String, current: VoipMessageStatus, detail: String): Update? {
        val update = decide(current, Outcome.NotConfirmed) ?: return null
        if (!id.startsWith(PIECES_ROW_PREFIX)) return update
        return Update(if (current == VoipMessageStatus.QUEUED) VoipMessageStatus.FAILED else update.status, detail)
    }
}
