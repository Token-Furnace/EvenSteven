package org.evensteven.phone.ui.messages

import org.evensteven.smsprovider.SmsEligibility
import org.evensteven.smsprovider.SmsSubscriptionCandidate
import org.evensteven.smsprovider.SmsSubscriptionEligibility
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the pure SIM-loss gate + block latch (issue #41 AC2 user leg).
 *
 * Pure layer only: no Android, no Compose; every verdict is asserted on the
 * sealed types this file's production code returns.
 */
class MessagesSimLossTest {

    // ------------------------------------------------------------ fixtures

    private fun candidate(
        subscriptionId: Int,
        smsCapable: Boolean = true,
        enabled: Boolean = true,
        slotIndex: Int = subscriptionId,
        isDefaultSmsSubscription: Boolean = false,
    ) = SmsSubscriptionCandidate(
        subscriptionId = subscriptionId,
        slotIndex = slotIndex,
        smsCapable = smsCapable,
        enabled = enabled,
        isDefaultSmsSubscription = isDefaultSmsSubscription,
    )

    private fun unique(candidate: SmsSubscriptionCandidate) =
        SmsSubscriptionEligibilityDecision.UniqueEligible(candidate)

    private fun stale(selectedSubscriptionId: Int) =
        SmsSubscriptionEligibilityDecision.SelectionStale(selectedSubscriptionId)

    private val noneEligible: SmsSubscriptionEligibilityDecision
        get() = SmsSubscriptionEligibilityDecision.NoneEligible

    private fun ambiguous(candidates: List<SmsSubscriptionCandidate>) =
        SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice(candidates)

    private fun notReady(eligibility: SmsEligibility) =
        SmsSubscriptionEligibilityDecision.NotReady(eligibility)

    private fun decide(
        candidates: List<SmsSubscriptionCandidate>,
        selectedSubscriptionId: Int?,
        eligibility: SmsEligibility = SmsEligibility.READY,
    ) = SmsSubscriptionEligibility.decide(candidates, selectedSubscriptionId, eligibility)

    // ------------------------------------------------------------ (a) chosen SIM gone before send

    @Test
    fun chosenSimGoneBeforeSendBlocksSelectionStaleWithLabel() {
        // The user chose subscription 7; only subscription 1 is eligible now.
        val decision = decide(listOf(candidate(1)), selectedSubscriptionId = 7)
        assertTrue(decision is SmsSubscriptionEligibilityDecision.SelectionStale)

        val verdict = simLossBlock(decision, chosenSubscriptionId = 7, lineLabel = "SIM 1")
        val blocked = verdict as? Blocked
        assertNotNull("gone chosen SIM must block", blocked)
        assertEquals(SimLossReasonKind.SelectionStale, blocked?.reasonKind)
        assertEquals(7, blocked?.selectedSubscriptionId)
        assertEquals("SIM 1", blocked?.lineLabel)
    }

    @Test
    fun chosenSimDisabledBeforeSendBlocksSelectionStaleCarryingStaleId() {
        val decision = stale(selectedSubscriptionId = 3)
        val verdict = simLossBlock(decision, chosenSubscriptionId = 3, lineLabel = "Line Three")
        val blocked = verdict as Blocked
        assertEquals(SimLossReasonKind.SelectionStale, blocked.reasonKind)
        assertEquals(3, blocked.selectedSubscriptionId)
        assertEquals("Line Three", blocked.lineLabel)
    }

    @Test
    fun chosenSimNotSmsCapableBeforeSendBlocksSelectionStale() {
        // 7 was chosen but is now SMS-incapable: decide reports SelectionStale.
        val decision = decide(
            listOf(candidate(7, smsCapable = false)),
            selectedSubscriptionId = 7,
        )
        assertTrue(decision is SmsSubscriptionEligibilityDecision.SelectionStale)
        val blocked = simLossBlock(decision, 7, "SIM 7") as Blocked
        assertEquals(SimLossReasonKind.SelectionStale, blocked.reasonKind)
        assertEquals(7, blocked.selectedSubscriptionId)
    }

    @Test
    fun blockedVerdictLatchesBlockedAndNotSendable() {
        val blocked = Blocked(
            reasonKind = SimLossReasonKind.SelectionStale,
            selectedSubscriptionId = 7,
            lineLabel = "SIM 1",
        )
        var latch = SimLossLatch()
        assertFalse(latch.blocked)
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnBlocked(blocked))
        assertTrue(latch.blocked)
        assertEquals(blocked, latch.reason)
        assertFalse("blocked latch must not be sendable", latch.sendable)
        assertFalse(latch.sendableAfterChoice)
    }

    // ------------------------------------------------------------ (b) UniqueEligible for another subscription

    @Test
    fun uniqueEligibleNamingAnotherSubscriptionBlocksWithoutRetarget() {
        val decision = unique(candidate(2))
        val verdict = simLossBlock(decision, chosenSubscriptionId = 1, lineLabel = "SIM 1")
        val blocked = verdict as? Blocked
        assertNotNull("UniqueEligible for another subscription must block", blocked)
        assertEquals(SimLossReasonKind.SelectionStale, blocked?.reasonKind)
        assertEquals(1, blocked?.selectedSubscriptionId)
        assertEquals("SIM 1", blocked?.lineLabel)
    }

    @Test
    fun uniqueEligibleNamingChosenSubscriptionIsSendable() {
        val decision = unique(candidate(5))
        assertEquals(Sendable, simLossBlock(decision, chosenSubscriptionId = 5, lineLabel = "SIM 5"))
    }

    @Test
    fun uniqueEligibleWithoutChosenSubscriptionIdBlocksFailClosed() {
        val decision = unique(candidate(5))
        val verdict = simLossBlock(decision, chosenSubscriptionId = null, lineLabel = "SIM 5")
        val blocked = verdict as? Blocked
        assertNotNull("no chosen id must not silently re-target", blocked)
        assertEquals(SimLossReasonKind.SelectionStale, blocked?.reasonKind)
        assertNull(blocked?.selectedSubscriptionId)
    }

    @Test
    fun uniqueEligibleFromNoSelectionBranchNamingDifferentSubscriptionBlocks() {
        // No selection, exactly one eligible candidate: the gate names it, but
        // the composer's chosen line is another subscription -> block.
        val decision = decide(listOf(candidate(2)), selectedSubscriptionId = null)
        assertTrue(decision is SmsSubscriptionEligibilityDecision.UniqueEligible)
        val verdict = simLossBlock(decision, chosenSubscriptionId = 1, lineLabel = "Chosen Line")
        val blocked = verdict as Blocked
        assertEquals(SimLossReasonKind.SelectionStale, blocked.reasonKind)
        assertEquals(1, blocked.selectedSubscriptionId)
        assertEquals("Chosen Line", blocked.lineLabel)
    }

    @Test
    fun twoArgOverloadWithoutChosenIdBlocksUniqueEligibleFailClosed() {
        val decision = unique(candidate(4))
        val verdict = simLossBlock(decision, lineLabel = "SIM 4")
        val blocked = verdict as? Blocked
        assertNotNull(blocked)
        assertEquals(SimLossReasonKind.SelectionStale, blocked?.reasonKind)
    }

    @Test
    fun twoArgOverloadStillReportsStaleSelectionId() {
        val decision = stale(selectedSubscriptionId = 9)
        val blocked = simLossBlock(decision, lineLabel = "SIM 9") as Blocked
        assertEquals(SimLossReasonKind.SelectionStale, blocked.reasonKind)
        assertEquals(9, blocked.selectedSubscriptionId)
        assertEquals("SIM 9", blocked.lineLabel)
    }

    // ------------------------------------------------------------ (c) ambiguous / none / notReady block with kind

    @Test
    fun ambiguousRequiresChoiceBlocksWithKind() {
        val decision = ambiguous(listOf(candidate(1), candidate(2)))
        val blocked = simLossBlock(decision, chosenSubscriptionId = null, lineLabel = null) as Blocked
        assertEquals(SimLossReasonKind.AmbiguousRequiresChoice, blocked.reasonKind)
    }

    @Test
    fun noneEligibleBlocksWithKind() {
        val blocked = simLossBlock(noneEligible, chosenSubscriptionId = null, lineLabel = "SIM 1") as Blocked
        assertEquals(SimLossReasonKind.NoneEligible, blocked.reasonKind)
        assertEquals("SIM 1", blocked.lineLabel)
    }

    @Test
    fun notReadyBlocksWithRoleKindForEveryNotReadyCategory() {
        for (eligibility in listOf(
                SmsEligibility.UNAVAILABLE,
                SmsEligibility.NOT_HELD,
                SmsEligibility.MISSING_PERMISSION,
                SmsEligibility.REVOKED,
        )) {
            val decision = notReady(eligibility)
            val blocked = simLossBlock(decision, chosenSubscriptionId = 2, lineLabel = "SIM 2") as Blocked
            val kind = blocked.reasonKind as? SimLossReasonKind.NotReady
            assertNotNull("$eligibility must block with NotReady kind", kind)
            assertEquals(eligibility.name, kind?.role)
            assertEquals(2, blocked.selectedSubscriptionId)
        }
    }

    @Test
    fun notReadyDominatesEvenWhenUniqueEligibleWouldMatch() {
        val decision = notReady(SmsEligibility.REVOKED)
        val blocked = simLossBlock(decision, chosenSubscriptionId = 2, lineLabel = "SIM 2") as Blocked
        assertEquals(SimLossReasonKind.NotReady("REVOKED"), blocked.reasonKind)
    }

    @Test
    fun gateDecisionsProduceTheDocumentedKinds() {
        assertEquals(
            SimLossReasonKind.SelectionStale,
            (simLossBlock(stale(4), 4, "L") as Blocked).reasonKind,
        )
        assertEquals(
            SimLossReasonKind.NoneEligible,
            (simLossBlock(noneEligible, null, null) as Blocked).reasonKind,
        )
        assertEquals(
            SimLossReasonKind.AmbiguousRequiresChoice,
            (simLossBlock(ambiguous(emptyList()), null, null) as Blocked).reasonKind,
        )
        assertEquals(
            SimLossReasonKind.NotReady("NOT_HELD"),
            (simLossBlock(notReady(SmsEligibility.NOT_HELD), null, null) as Blocked).reasonKind,
        )
    }

    // ------------------------------------------------------------ (d) late/mid-send categories

    @Test
    fun carrierSendSubscriptionLostMapsToSimLossBlockNamingLine() {
        val blocked = mapCategory("carrier_send_subscription_lost", lineLabel = "SIM 1")
        assertNotNull(blocked)
        assertEquals(SimLossReasonKind.SelectionStale, blocked?.reasonKind)
        assertEquals("SIM 1", blocked?.lineLabel)
        assertNull(blocked?.selectedSubscriptionId)
    }

    @Test
    fun carrierGateRefusedMapsToSimLossBlockNamingLine() {
        val blocked = mapCategory("carrier_gate_refused", lineLabel = "Work SIM")
        assertNotNull(blocked)
        assertEquals(SimLossReasonKind.SelectionStale, blocked?.reasonKind)
        assertEquals("Work SIM", blocked?.lineLabel)
    }

    @Test
    fun carrierSendHasUnknownIsNotADefinitiveBlock() {
        assertNull(mapCategory("carrier_send_has_unknown", lineLabel = "SIM 1"))
    }

    @Test
    fun unknownCategoryIsNull() {
        assertNull(mapCategory("totally_unknown_category", lineLabel = "SIM 1"))
        assertNull(mapCategory("", lineLabel = null))
    }

    @Test
    fun partialFailureStaysFailureDetailNotSimLossBlock() {
        assertNull(mapCategory("carrier_send_partial_failure", lineLabel = "SIM 1"))
    }

    @Test
    fun nonSimLossInfrastructureCategoriesAreNull() {
        for (category in listOf("sms_role_not_held", "no_sms_manager", "divide_failed")) {
            assertNull("$category must not become a sim-loss block", mapCategory(category, lineLabel = "SIM 1"))
        }
    }

    @Test
    fun simLossBlockReasonFeedsLatchAndIsUserVisible() {
        val blocked = mapCategory("carrier_send_subscription_lost", lineLabel = "SIM 1")!!
        var latch = SimLossLatch()
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnBlocked(blocked))
        assertTrue(latch.blocked)
        assertEquals(blocked, latch.reason)
        assertFalse(latch.sendable)
    }

    // ------------------------------------------------------------ (e) latch state machine

    @Test
    fun lineChosenClearsBlockButNeverAutoSends() {
        val reason = Blocked(SimLossReasonKind.SelectionStale, 7, "SIM 1")
        var latch = SimLossLatch(blocked = true, reason = reason, chosenLineId = "line-7")
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnLineChosen("line-9"))
        assertFalse("choice clears the block", latch.blocked)
        assertNull(latch.reason)
        assertEquals("line-9", latch.chosenLineId)
        assertFalse(
            "choosing a line alone must never auto-send",
            latch.sendableAfterChoice,
        )
        assertFalse("no auto-send before the explicit send action", latch.sendable)
    }

    @Test
    fun sendableAfterChoiceStaysFalseUntilExplicitSendAction() {
        var latch = SimLossLatch()
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnLineChosen("line-1"))
        assertFalse(latch.sendableAfterChoice)
        assertFalse(latch.sendable)

        // Still false after a draft change and another selection change.
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnDraftChanged)
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnLineChosen("line-2"))
        assertFalse("selection change alone never auto-sends", latch.sendableAfterChoice)
        assertFalse(latch.sendable)

        // The explicit send action flips it.
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnSendDispatched(success = true))
        assertTrue(latch.sendableAfterChoice)
        assertTrue(latch.sendable)
        assertFalse(latch.blocked)
        assertNull(latch.reason)
    }

    @Test
    fun changingSelectionAloneNeverAutoSendsEvenAfterSuccessfulDispatch() {
        var latch = SimLossLatch(sendableAfterChoice = true)
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnLineChosen("line-3"))
        assertFalse("re-selecting must clear the auto-send flag", latch.sendableAfterChoice)
        assertFalse(latch.sendable)
    }

    @Test
    fun sendDispatchedClearsBlockOnlyOnSuccess() {
        val reason = Blocked(SimLossReasonKind.SelectionStale, 7, "SIM 1")
        var latch = SimLossLatch(blocked = true, reason = reason, chosenLineId = "line-7")

        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnSendDispatched(success = false))
        assertTrue("failed dispatch keeps the block", latch.blocked)
        assertEquals(reason, latch.reason)
        assertFalse(latch.sendableAfterChoice)

        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnSendDispatched(success = true))
        assertFalse("success clears the block", latch.blocked)
        assertNull(latch.reason)
        assertTrue(latch.sendableAfterChoice)
        // Centralized clear (seat-B L1): a stale chosen line must never
        // survive a successful send into the next compose.
        assertNull(latch.chosenLineId)
    }

    @Test
    fun sendDispatchedDefaultIsSuccess() {
        var latch = SimLossLatch(blocked = true, reason = Blocked(SimLossReasonKind.NoneEligible))
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnSendDispatched())
        assertFalse(latch.blocked)
        assertNull(latch.reason)
    }

    @Test
    fun blockReassertsOnNewLossAfterChoiceClearedIt() {
        var latch = SimLossLatch(blocked = true, reason = Blocked(SimLossReasonKind.SelectionStale, 7, "SIM 1"), chosenLineId = "line-7")
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnLineChosen("line-9"))
        assertFalse(latch.blocked)

        val newLoss = Blocked(SimLossReasonKind.SelectionStale, 9, "SIM 9")
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnBlocked(newLoss))
        assertTrue("new loss re-asserts the block", latch.blocked)
        assertEquals(newLoss, latch.reason)
        assertEquals("line-9", latch.chosenLineId)
        assertFalse(latch.sendable)
        assertFalse(latch.sendableAfterChoice)
    }

    @Test
    fun draftChangeKeepsBlock() {
        val reason = Blocked(SimLossReasonKind.SelectionStale, 7, "SIM 1")
        var latch = SimLossLatch(blocked = true, reason = reason, chosenLineId = "line-7", sendableAfterChoice = false)
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnDraftChanged)
        assertTrue("draft change keeps the block", latch.blocked)
        assertEquals(reason, latch.reason)
        assertEquals("line-7", latch.chosenLineId)
        assertFalse(latch.sendable)

        // An unblocked latch stays unblocked across draft changes.
        val clean = reduceSimLossLatch(SimLossLatch(), SimLossLatchEvent.OnDraftChanged)
        assertFalse(clean.blocked)
        assertNull(clean.reason)
    }

    @Test
    fun latchDefaultsAreUnblocked() {
        val latch = SimLossLatch()
        assertFalse(latch.blocked)
        assertNull(latch.reason)
        assertNull(latch.chosenLineId)
        assertFalse(latch.sendableAfterChoice)
        assertFalse(latch.sendable)
    }

    @Test
    fun onBlockedCarriesReasonAndKeepsChosenLine() {
        val reason = Blocked(SimLossReasonKind.NotReady("REVOKED"), lineLabel = "SIM 1")
        var latch = SimLossLatch(chosenLineId = "line-1")
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnBlocked(reason))
        assertTrue(latch.blocked)
        assertEquals(reason, latch.reason)
        assertEquals("line-1", latch.chosenLineId)
        assertFalse(latch.sendableAfterChoice)
    }
}
