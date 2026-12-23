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
 * First terminal wins: [VoipMessageStatus.SENT], [VoipMessageStatus.DELIVERED],
 * [VoipMessageStatus.FAILED] and [VoipMessageStatus.REJECTED] are settled and are never overwritten.
 * [VoipMessageStatus.RECEIVED] (an incoming message) is likewise never changed
 * by an outgoing-message outcome.
 */
object SipMessageOutcomePolicy {

    /** One engine/deadline fact about an outgoing SIP MESSAGE. */
    sealed interface Outcome {
        /** The engine saw a 2xx final response for the MESSAGE transaction. */
        data object Accepted : Outcome

        /** The send failed without a SIP answer (transport, engine); [detail] says why. */
        data class Failed(val detail: String) : Outcome

        /**
         * The server answered the MESSAGE with a final non-2xx response, so it
         * refused the text; [detail] is its reason phrase as received, or
         * the status code when it sent no phrase. RFC 3428 section 7: "A 4xx or 5xx response indicates that
         * the message was not delivered successfully. A 6xx response means it
         * was delivered successfully, but refused."
         */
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
     * [Outcome.Failed], [Outcome.Refused] or [Outcome.NotConfirmed].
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
            is Outcome.Refused -> when (current) {
                VoipMessageStatus.QUEUED,
                VoipMessageStatus.SENDING,
                VoipMessageStatus.UNKNOWN -> Update(VoipMessageStatus.REJECTED, outcome.detail)
                else -> null
            }
            is Outcome.NotConfirmed -> when (current) {
                VoipMessageStatus.QUEUED,
                VoipMessageStatus.SENDING -> Update(VoipMessageStatus.UNKNOWN, "")
                else -> null
            }
        }
}
