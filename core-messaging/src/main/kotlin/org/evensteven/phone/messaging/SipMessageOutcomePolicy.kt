package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus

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
            is Outcome.NotConfirmed -> when (current) {
                VoipMessageStatus.QUEUED,
                VoipMessageStatus.SENDING -> Update(VoipMessageStatus.UNKNOWN, "")
                else -> null
            }
        }
}
