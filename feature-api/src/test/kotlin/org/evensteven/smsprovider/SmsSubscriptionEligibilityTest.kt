package org.evensteven.smsprovider

import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision.NoneEligible
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision.NotReady
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision.SelectionStale
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision.UniqueEligible
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the unique SMS subscription gate (issue #41): exactly one
 * eligible subscription may be used, an explicit selection must still
 * match it, and a platform default never silently breaks ambiguity.
 */
class SmsSubscriptionEligibilityTest {

    private fun candidate(
        subscriptionId: Int,
        slotIndex: Int = subscriptionId,
        smsCapable: Boolean = true,
        enabled: Boolean = true,
        isDefaultSmsSubscription: Boolean = false,
    ) = SmsSubscriptionCandidate(
        subscriptionId, slotIndex, smsCapable, enabled, isDefaultSmsSubscription)

    private fun decide(
        candidates: List<SmsSubscriptionCandidate>,
        selectedSubscriptionId: Int? = null,
        eligibility: SmsEligibility = SmsEligibility.READY,
    ) = SmsSubscriptionEligibility.decide(
        candidates, selectedSubscriptionId, eligibility)

    @Test
    fun zeroEligibleWithNoSelectionIsNoneEligible() {
        assertEquals(NoneEligible, decide(emptyList()))
        assertEquals(
            NoneEligible,
            decide(listOf(candidate(1, enabled = false))),
        )
    }

    @Test
    fun exactlyOneEligibleWithNoSelectionIsUnique() {
        val only = candidate(2)
        assertEquals(
            UniqueEligible(only),
            decide(listOf(candidate(1, enabled = false), only)),
        )
    }

    @Test
    fun twoEligibleWithNoSelectionIsAmbiguousEvenWithDefault() {
        val first = candidate(1, isDefaultSmsSubscription = true)
        val second = candidate(2)

        val decision = decide(listOf(first, second))

        assertEquals(AmbiguousRequiresChoice(listOf(first, second)), decision)
    }

    @Test
    fun explicitSelectionAmongSeveralEligibleIsUnique() {
        val chosen = candidate(2)
        assertEquals(
            UniqueEligible(chosen),
            decide(
                listOf(candidate(1), chosen),
                selectedSubscriptionId = 2,
            ),
        )
    }

    @Test
    fun selectionPresentWhileAnotherIsEligibleStaysWithTheSelection() {
        val chosen = candidate(1)
        assertEquals(
            UniqueEligible(chosen),
            decide(listOf(chosen), selectedSubscriptionId = 1),
        )
    }

    @Test
    fun staleSelectionIsReportedNotMovedToAnotherSubscription() {
        // Selected 9 is gone; 1 is eligible but must not be substituted.
        assertEquals(
            SelectionStale(9),
            decide(listOf(candidate(1)), selectedSubscriptionId = 9),
        )
        assertEquals(
            SelectionStale(9),
            decide(emptyList(), selectedSubscriptionId = 9),
        )
    }

    @Test
    fun disabledSelectionIsStale() {
        assertEquals(
            SelectionStale(1),
            decide(
                listOf(candidate(1, enabled = false), candidate(2)),
                selectedSubscriptionId = 1,
            ),
        )
    }

    @Test
    fun smsIncapableCandidatesAreExcluded() {
        val capable = candidate(2)
        assertEquals(
            UniqueEligible(capable),
            decide(listOf(candidate(1, smsCapable = false), capable)),
        )
        assertEquals(
            SelectionStale(1),
            decide(
                listOf(candidate(1, smsCapable = false), capable),
                selectedSubscriptionId = 1,
            ),
        )
        assertEquals(
            NoneEligible,
            decide(listOf(candidate(1, smsCapable = false))),
        )
    }

    @Test
    fun notReadyDominatesCandidatesAndSelection() {
        val candidates = listOf(candidate(1))
        assertEquals(
            NotReady(SmsEligibility.REVOKED),
            decide(candidates, eligibility = SmsEligibility.REVOKED),
        )
        assertEquals(
            NotReady(SmsEligibility.NOT_HELD),
            decide(
                candidates,
                selectedSubscriptionId = 1,
                eligibility = SmsEligibility.NOT_HELD,
            ),
        )
        assertEquals(
            NotReady(SmsEligibility.UNAVAILABLE),
            decide(
                emptyList(),
                selectedSubscriptionId = 9,
                eligibility = SmsEligibility.UNAVAILABLE,
            ),
        )
    }

    @Test
    fun booleanRoleSignalMapsOntoReady() {
        val only = candidate(1)
        assertEquals(
            UniqueEligible(only),
            SmsSubscriptionEligibility.decide(listOf(only), null, roleReadyNow = true),
        )
        val blocked = SmsSubscriptionEligibility.decide(
            listOf(only), null, roleReadyNow = false)
        assertTrue(blocked is NotReady)
        assertEquals(
            SmsEligibility.UNAVAILABLE,
            (blocked as NotReady).eligibility,
        )
    }

    @Test
    fun duplicateEligibleRowsCannotSatisfyAnExactSelection() {
        val row = candidate(1)
        assertEquals(
            SelectionStale(1),
            decide(listOf(row, row.copy(slotIndex = 99)), selectedSubscriptionId = 1),
        )
    }
}
