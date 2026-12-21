package org.evensteven.counterjoin

/**
 * Offer-once state per message (spec line 10 rule 4 + brief rule 4/10).
 *
 * Before sending on a plain SIP line, when the encoding analysis says replacing
 * curly quotes / long dashes and similar with plain ones changes the encoding,
 * the offer "sends as N pieces instead of M" is shown ONCE per message - never
 * re-offered for the same message (retry after failure must not re-offer).
 * The user choice (original or replacement) is honored for the whole message.
 *
 * State is keyed by messageId and persists in the instance: the first decide
 * for a messageId fixes its offer fate (Offer when analysisSendsAs != null,
 * otherwise NoOffer); once offered or chosen, decide never returns Offer
 * again. The first recorded choice wins (a stray late choice cannot flip an
 * honored one); both choices are accepted for the whole message.
 */
class CounterJoinOfferState {

    sealed class OfferDecision {
        data object NoOffer : OfferDecision()
        data class Offer(val sendsAsNPieces: Int, val insteadOfMPieces: Int) : OfferDecision()

        // Skeleton fix (REPORT): these were "data class" with no primary
        // constructor parameter, which does not compile; data object matches
        // the NoOffer pattern and the pinned variant names.
        data object ChosenOriginal : OfferDecision()
        data object ChosenReplacement : OfferDecision()
    }

    private enum class EntryState { Offered, ChosenOriginal, ChosenReplacement }

    private val entries = HashMap<String, EntryState>()

    /**
     * [messageId] identifies one user message (send group). Returns the offer
     * decision; once offered or chosen for [messageId] never offers again.
     */
    fun decide(messageId: String, analysisSendsAs: Int?, insteadOf: Int): OfferDecision = synchronized(this) {
        when (entries[messageId]) {
            EntryState.ChosenOriginal -> OfferDecision.ChosenOriginal
            EntryState.ChosenReplacement -> OfferDecision.ChosenReplacement
            // Offered already (never offer again).
            EntryState.Offered -> OfferDecision.NoOffer
            null -> if (analysisSendsAs != null) {
                entries[messageId] = EntryState.Offered
                OfferDecision.Offer(sendsAsNPieces = analysisSendsAs, insteadOfMPieces = insteadOf)
            } else {
                // Lenient lock (check DISAGREE fix): a null analysis never
                // offered, so the messageId stays unlocked; a later decide
                // with a non-null analysis may still issue the Offer once.
                OfferDecision.NoOffer
            }
        }
    }

    /**
     * User picked original (curly quotes kept). Honored for the whole message.
     * First recorded choice wins; skeleton fix (REPORT): the placeholder
     * expression body could not compile (Nothing inference), the method now
     * records the choice.
     */
    fun chooseOriginal(messageId: String) {
        synchronized(this) {
            if (entries[messageId] != EntryState.ChosenOriginal && entries[messageId] != EntryState.ChosenReplacement) {
                entries[messageId] = EntryState.ChosenOriginal
            }
        }
    }

    /**
     * User picked the replacement (plain characters). Honored for the whole
     * message. First recorded choice wins; see [chooseOriginal].
     */
    fun chooseReplacement(messageId: String) {
        synchronized(this) {
            if (entries[messageId] != EntryState.ChosenOriginal && entries[messageId] != EntryState.ChosenReplacement) {
                entries[messageId] = EntryState.ChosenReplacement
            }
        }
    }
}
