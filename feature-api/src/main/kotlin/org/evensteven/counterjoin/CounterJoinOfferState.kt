package org.evensteven.counterjoin

/**
 * #747: the offer "sends as N pieces instead of M" is shown once per message,
 * and the answer holds for the whole message, also when a send that stored
 * nothing puts the text back in the composer and the user sends it again.
 *
 * A message has no id before it is stored, so [decide] takes a key made of the
 * line, the recipient and the text. [forget] ends the message: the same words
 * written later are a new message and are asked about again.
 */
class CounterJoinOfferState {

    sealed class OfferDecision {
        /** Nothing to ask: no gain, or asked before and closed without an answer. The text leaves as written. */
        data object NoOffer : OfferDecision()
        data class Offer(val sendsAsNPieces: Int, val insteadOfMPieces: Int) : OfferDecision()
        data object ChosenOriginal : OfferDecision()
        data object ChosenReplacement : OfferDecision()
    }

    private enum class EntryState { Offered, ChosenOriginal, ChosenReplacement }

    /** Drafts that are asked about and then never sent must not pile up in memory. */
    private val entries = object : LinkedHashMap<String, EntryState>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, EntryState>): Boolean =
            size > MAX_OPEN_MESSAGES
    }

    /** [analysisSendsAs] is null when plain characters gain nothing; that alone does not use up the offer. */
    @Synchronized
    fun decide(messageId: String, analysisSendsAs: Int?, insteadOf: Int): OfferDecision =
        when (entries[messageId]) {
            EntryState.ChosenOriginal -> OfferDecision.ChosenOriginal
            EntryState.ChosenReplacement -> OfferDecision.ChosenReplacement
            EntryState.Offered -> OfferDecision.NoOffer
            null -> if (analysisSendsAs != null) {
                entries[messageId] = EntryState.Offered
                OfferDecision.Offer(sendsAsNPieces = analysisSendsAs, insteadOfMPieces = insteadOf)
            } else {
                OfferDecision.NoOffer
            }
        }

    /** Keep the characters as written. The first answer wins. */
    fun chooseOriginal(messageId: String) = choose(messageId, EntryState.ChosenOriginal)

    /** Use plain characters. The first answer wins. */
    fun chooseReplacement(messageId: String) = choose(messageId, EntryState.ChosenReplacement)

    /** The message has left the composer for good, or the question went away before the user saw it through. */
    @Synchronized
    fun forget(messageId: String) {
        entries.remove(messageId)
    }

    @Synchronized
    private fun choose(messageId: String, choice: EntryState) {
        val now = entries[messageId]
        if (now == null || now == EntryState.Offered) entries[messageId] = choice
    }

    companion object {
        internal const val MAX_OPEN_MESSAGES = 16

        fun messageKey(accountId: String, target: String, text: String): String =
            "$accountId|${target.trim()}|${text.trim()}"
    }
}
