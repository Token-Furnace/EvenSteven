package org.evensteven.counterjoin

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Offer-once state tests for [CounterJoinOfferState] (tracking #747, spec line
 * 10 rule 4): the "sends as N pieces instead of M" offer is shown ONCE per
 * message; once offered or chosen for a messageId it is never offered again;
 * the user choice (original or replacement) is honored for the whole message;
 * a retry of the same messageId must NOT re-offer.
 */
class CounterJoinOfferStateTest {

    private val offerState = CounterJoinOfferState()

    @Test
    fun firstDecideWithAnalysisOffers() {
        val decision = offerState.decide("msg1", analysisSendsAs = 3, insteadOf = 4)
        assertEquals(CounterJoinOfferState.OfferDecision.Offer(sendsAsNPieces = 3, insteadOfMPieces = 4), decision)
        decision as CounterJoinOfferState.OfferDecision.Offer
        assertEquals(3, decision.sendsAsNPieces)
        assertEquals(4, decision.insteadOfMPieces)
    }

    @Test
    fun neverOffersTwiceForSameMessage() {
        assertEquals(
            CounterJoinOfferState.OfferDecision.Offer(sendsAsNPieces = 3, insteadOfMPieces = 4),
            offerState.decide("msg1", 3, 4),
        )
        // Second decide for the same messageId (e.g. retry after failure):
        // never offer again.
        val again = offerState.decide("msg1", 3, 4)
        assertEquals(CounterJoinOfferState.OfferDecision.NoOffer, again)
    }

    @Test
    fun offeredButUnchosenReturnsNoOfferOnLaterDecide() {
        offerState.decide("msg1", 3, 4)
        // Offer was shown but the user has not chosen yet: still no re-offer,
        // even with different analysis numbers.
        assertEquals(CounterJoinOfferState.OfferDecision.NoOffer, offerState.decide("msg1", 5, 9))
    }

    @Test
    fun retryAfterChoosingReplacementDoesNotReoffer() {
        offerState.decide("msg1", 3, 4)
        offerState.chooseReplacement("msg1")
        // Retry of the same message: the choice is honored, no new offer.
        assertEquals(
            CounterJoinOfferState.OfferDecision.ChosenReplacement,
            offerState.decide("msg1", 3, 4),
        )
    }

    @Test
    fun chooseOriginalIsHonoredForWholeMessage() {
        offerState.decide("msg1", 3, 4)
        offerState.chooseOriginal("msg1")
        assertEquals(
            CounterJoinOfferState.OfferDecision.ChosenOriginal,
            offerState.decide("msg1", 3, 4),
        )
        // And it stays honored on every later decide.
        assertEquals(
            CounterJoinOfferState.OfferDecision.ChosenOriginal,
            offerState.decide("msg1", null, 4),
        )
    }

    @Test
    fun chooseReplacementIsHonoredForWholeMessage() {
        offerState.decide("msg1", 3, 4)
        offerState.chooseReplacement("msg1")
        assertEquals(
            CounterJoinOfferState.OfferDecision.ChosenReplacement,
            offerState.decide("msg1", 3, 4),
        )
        assertEquals(
            CounterJoinOfferState.OfferDecision.ChosenReplacement,
            offerState.decide("msg1", 2, 7),
        )
    }

    @Test
    fun stateIsIndependentPerMessage() {
        assertEquals(
            CounterJoinOfferState.OfferDecision.Offer(sendsAsNPieces = 3, insteadOfMPieces = 4),
            offerState.decide("msg1", 3, 4),
        )
        // A different message gets its own once-per-message offer.
        assertEquals(
            CounterJoinOfferState.OfferDecision.Offer(sendsAsNPieces = 2, insteadOfMPieces = 5),
            offerState.decide("msg2", 2, 5),
        )
        offerState.chooseOriginal("msg1")
        assertEquals(CounterJoinOfferState.OfferDecision.ChosenOriginal, offerState.decide("msg1", 3, 4))
        // msg2 was offered but not chosen: no re-offer, choice still possible.
        assertEquals(CounterJoinOfferState.OfferDecision.NoOffer, offerState.decide("msg2", 2, 5))
        offerState.chooseReplacement("msg2")
        assertEquals(CounterJoinOfferState.OfferDecision.ChosenReplacement, offerState.decide("msg2", 2, 5))
    }

    @Test
    fun nullAnalysisMeansNoOfferAndDoesNotLock() {
        // Analysis says the replacement does not change the encoding: no offer.
        assertEquals(
            CounterJoinOfferState.OfferDecision.NoOffer,
            offerState.decide("msg1", analysisSendsAs = null, insteadOf = 4),
        )
        // A null analysis never offered, so the message stays unlocked: a
        // later non-null analysis may still issue the Offer once (check
        // DISAGREE fix, lenient lock).
        assertEquals(
            CounterJoinOfferState.OfferDecision.Offer(sendsAsNPieces = 3, insteadOfMPieces = 4),
            offerState.decide("msg1", 3, 4),
        )
        // Offered now: never re-offer.
        assertEquals(
            CounterJoinOfferState.OfferDecision.NoOffer,
            offerState.decide("msg1", 2, 7),
        )
    }

    @Test
    fun choiceWithoutPriorDecideIsHonored() {
        // User picked before any decide (e.g. choice made from a pending dialog).
        offerState.chooseReplacement("msg1")
        assertEquals(
            CounterJoinOfferState.OfferDecision.ChosenReplacement,
            offerState.decide("msg1", 3, 4),
        )
    }

    @Test
    fun firstChoiceWinsOnceHonored() {
        offerState.chooseOriginal("msg1")
        // A stray/late second choice cannot flip an honored choice.
        offerState.chooseReplacement("msg1")
        assertEquals(
            CounterJoinOfferState.OfferDecision.ChosenOriginal,
            offerState.decide("msg1", 3, 4),
        )
    }

    @Test
    fun forgottenMessageIsAskedAboutAgain() {
        val offer = CounterJoinOfferState.OfferDecision.Offer(sendsAsNPieces = 3, insteadOfMPieces = 4)
        offerState.decide("msg1", 3, 4)
        offerState.chooseReplacement("msg1")
        offerState.forget("msg1")
        // The same words written again are a new message: the old answer must not apply.
        assertEquals(offer, offerState.decide("msg1", 3, 4))
        offerState.forget("msg1")
        assertEquals(offer, offerState.decide("msg1", 3, 4))
    }

    @Test
    fun onlyTheNewestUnsentMessagesAreRemembered() {
        val max = CounterJoinOfferState.MAX_OPEN_MESSAGES
        for (i in 0..max) offerState.decide("msg$i", 3, 4)
        assertEquals(CounterJoinOfferState.OfferDecision.NoOffer, offerState.decide("msg$max", 3, 4))
        assertEquals(CounterJoinOfferState.OfferDecision.NoOffer, offerState.decide("msg1", 3, 4))
        assertEquals(
            CounterJoinOfferState.OfferDecision.Offer(sendsAsNPieces = 3, insteadOfMPieces = 4),
            offerState.decide("msg0", 3, 4),
        )
    }

    @Test
    fun keySeparatesLineRecipientAndTextButNotOuterWhitespace() {
        val key = CounterJoinOfferState.messageKey("a", "6001", "text")
        assertEquals(key, CounterJoinOfferState.messageKey("a", " 6001 ", " text\n"))
        val others = setOf(
            CounterJoinOfferState.messageKey("b", "6001", "text"),
            CounterJoinOfferState.messageKey("a", "6002", "text"),
            CounterJoinOfferState.messageKey("a", "6001", "other"),
        )
        assertEquals(3, (others - key).size)
    }
}
