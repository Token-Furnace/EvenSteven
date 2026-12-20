package org.evensteven.counterjoin

/**
 * Offer-once state per message (spec line 10 rule 4 + brief rule 4/10).
 *
 * Before sending on a plain SIP line, when the encoding analysis says replacing
 * curly quotes / long dashes and similar with plain ones changes the encoding,
 * the offer "sends as N pieces instead of M" is shown ONCE per message - never
 * re-offered for the same message (retry after failure must not re-offer).
 * The user choice (original or replacement) is honored for the whole message.
 */
class CounterJoinOfferState {

    sealed class OfferDecision {
        data object NoOffer : OfferDecision()
        data class Offer(val sendsAsNPieces: Int, val insteadOfMPieces: Int) : OfferDecision()
        data class ChosenOriginal : OfferDecision()
        data class ChosenReplacement : OfferDecision()
    }

    /**
     * [messageId] identifies one user message (send group). Returns the offer
     * decision; once offered or chosen for [messageId] never offers again.
     */
    fun decide(messageId: String, analysisSendsAs: Int?, insteadOf: Int): OfferDecision =
        throw IllegalStateException("pace-logic")

    /** User picked original (curly quotes kept). Honored for the whole message. */
    fun chooseOriginal(messageId: String) = throw IllegalStateException("pace-logic")

    /** User picked the replacement (plain characters). Honored for the whole message. */
    fun chooseReplacement(messageId: String) = throw IllegalStateException("pace-logic")
}
