package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsTextSubscriptionChoiceTest {

    private fun sub(id: Int, slot: Int = 0) = SmsTextSubscription(id, slot)

    @Test
    fun smsRoleNoPhoneRoleOneSimPicksThatSim() {
        val decision = SmsTextSubscriptionChoice.decide(
            active = listOf(sub(7, slot = 0)),
            requested = null,
            selected = null,
            selectedIsUnresolvedSim = false,
            roleReadyNow = true,
        )
        val unique = decision as SmsSubscriptionEligibilityDecision.UniqueEligible
        assertEquals(7, unique.candidate.subscriptionId)
    }

    @Test
    fun twoSimsNoneSelectedRequiresChoice() {
        val decision = SmsTextSubscriptionChoice.decide(
            active = listOf(sub(1), sub(2)),
            requested = null,
            selected = null,
            selectedIsUnresolvedSim = false,
            roleReadyNow = true,
        )
        assertTrue(decision is SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice)
        val ambiguous = decision as SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice
        assertEquals(listOf(1, 2), ambiguous.candidates.map { it.subscriptionId })
    }

    @Test
    fun selectedSimGoneIsStale() {
        val decision = SmsTextSubscriptionChoice.decide(
            active = listOf(sub(2)),
            requested = null,
            selected = 1,
            selectedIsUnresolvedSim = false,
            roleReadyNow = true,
        )
        val stale = decision as SmsSubscriptionEligibilityDecision.SelectionStale
        assertEquals(1, stale.selectedSubscriptionId)
    }

    @Test
    fun lookupFailureFailsClosed() {
        val decision = SmsTextSubscriptionChoice.decide(
            active = null,
            requested = null,
            selected = null,
            selectedIsUnresolvedSim = false,
            roleReadyNow = true,
        )
        assertTrue(decision is SmsSubscriptionEligibilityDecision.NoneEligible)
    }

    @Test
    fun selectedSimCannotBeNamedFailsClosed() {
        // The app selected a SIM line but call inventory could not name its sub id.
        // With several active SIMs this must not silently send on another SIM.
        val decision = SmsTextSubscriptionChoice.decide(
            active = listOf(sub(9), sub(10)),
            requested = null,
            selected = null,
            selectedIsUnresolvedSim = true,
            roleReadyNow = true,
        )
        val stale = decision as SmsSubscriptionEligibilityDecision.SelectionStale
        assertEquals(-1, stale.selectedSubscriptionId)
    }

    @Test
    fun unresolvedSelectedSimWithOneActiveSimStaysStale() {
        // Review (#1299): an unresolved selected SIM must never silently send on
        // the only remaining active SIM; the caller resolves synthetic picker
        // lines itself (decideTextSim), the pure choice fails closed here.
        val decision = SmsTextSubscriptionChoice.decide(
            active = listOf(sub(9)),
            requested = null,
            selected = null,
            selectedIsUnresolvedSim = true,
            roleReadyNow = true,
        )
        val stale = decision as SmsSubscriptionEligibilityDecision.SelectionStale
        assertEquals(-1, stale.selectedSubscriptionId)
    }

    @Test
    fun requestedSimWinsOverSelection() {
        val decision = SmsTextSubscriptionChoice.decide(
            active = listOf(sub(1), sub(2)),
            requested = 2,
            selected = 1,
            selectedIsUnresolvedSim = false,
            roleReadyNow = true,
        )
        val unique = decision as SmsSubscriptionEligibilityDecision.UniqueEligible
        assertEquals(2, unique.candidate.subscriptionId)
    }

    @Test
    fun roleNotReadyBlocks() {
        val decision = SmsTextSubscriptionChoice.decide(
            active = listOf(sub(1)),
            requested = null,
            selected = null,
            selectedIsUnresolvedSim = false,
            roleReadyNow = false,
        )
        assertTrue(decision is SmsSubscriptionEligibilityDecision.NotReady)
    }
}
