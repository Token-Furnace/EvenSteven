package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #449/#462 coordinator-level cross-transport failure paths. These drive
 * [CrossTransportHoldTracker] in exactly the order UnifiedCallCoordinator
 * does (register before issuing the hold, feed both SIP confirmation paths,
 * feed expiry from resolveHoldExpiry, feed cellular snapshots, expire by
 * the shared 5 s window) and assert the actions the coordinator executes:
 *  - unconfirmed SIP hold: swap aborts, cellular untouched, late confirm no-op;
 *  - confirmed SIP hold (async signal AND reentrant ConfirmedWhileInFlight):
 *    cellular toggled exactly once;
 *  - outgoing cellular dial: expiry/resume-confirmation rolls the dial back;
 *  - outgoing SIP dial: unconfirmed cellular hold cancels the SIP dial;
 *  - cellular-primary swap: SIP resumes only on observed ON_HOLD, never on
 *    timeout or for another leg.
 *
 * Coordinator wiring itself (both confirmation paths, register-before-issue
 * ordering, expiry hook) is pinned by CrossTransportCoordinatorOrderingTest.
 */
class CrossTransportHoldTrackerTest {

    private var now = 1_000L
    private val tracker = CrossTransportHoldTracker { now }

    private fun registerSipSwap(): Long = tracker.register(
        kind = CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE,
        sipCallId = "sip-1",
        cellularCallId = "cell-1"
    )

    private fun registerCellSwap(): Long = tracker.register(
        kind = CrossTransportHoldTracker.Kind.CELLULAR_HOLD_THEN_SIP_RESUME,
        sipCallId = "sip-1",
        cellularCallId = "cell-1"
    )

    private fun registerOutgoingCellular(baselineCell: String? = null): Long = tracker.register(
        kind = CrossTransportHoldTracker.Kind.SIP_HOLD_FOR_CELLULAR_DIAL,
        sipCallId = "sip-1",
        cellularCallId = null,
        baselineCellularCallId = baselineCell
    )

    private fun registerOutgoingSip(baselineSip: String? = null): Long = tracker.register(
        kind = CrossTransportHoldTracker.Kind.CELLULAR_HOLD_FOR_SIP_DIAL,
        sipCallId = null,
        cellularCallId = "cell-1",
        baselineSipCallId = baselineSip
    )

    private fun toggleActions(actions: List<CrossTransportHoldTracker.Action>) =
        actions.filter { it.kind == CrossTransportHoldTracker.ActionKind.TOGGLE_CELLULAR }

    // ------------------------------------------------ SIP-primary swap

    @Test
    fun sipSwap_unconfirmedHoldExpiry_abortsWithoutTogglingCellular() {
        val token = registerSipSwap()

        val actions = tracker.onSipHoldExpired("sip-1")

        assertTrue(actions.isEmpty())
        assertFalse(tracker.isPending(token))
    }

    @Test
    fun sipSwap_lateConfirmationAfterExpiry_doesNotToggle() {
        registerSipSwap()
        tracker.onSipHoldExpired("sip-1")

        // PendingHoldRequests tombstone late-accepts this signal; the tracker
        // registration is already gone, so nothing may resurrect the swap.
        assertTrue(tracker.onSipHoldConfirmed("sip-1", hold = true).isEmpty())
    }

    @Test
    fun sipSwap_asyncConfirmation_togglesExactlyOnce() {
        registerSipSwap()

        val actions = tracker.onSipHoldConfirmed("sip-1", hold = true)

        assertEquals(1, toggleActions(actions).size)
        assertEquals("cell-1", toggleActions(actions).single().cellularCallId)
        // Duplicate/late signal: consumed registrations never fire again.
        assertTrue(tracker.onSipHoldConfirmed("sip-1", hold = true).isEmpty())
    }

    @Test
    fun sipSwap_reentrantConfirmationWhileInFlight_togglesOnce() {
        // Coordinator order for caveat#1: register BEFORE setSipHold; the
        // engine confirms reentrantly during eng.setHold, settling via
        // runHoldIssue's ConfirmedWhileInFlight branch, which feeds this
        // same entry point. The toggle must happen from that path alone.
        registerSipSwap()

        val actions = tracker.onSipHoldConfirmed("sip-1", hold = true)

        assertEquals(1, toggleActions(actions).size)
        assertTrue(tracker.onSipHoldConfirmed("sip-1", hold = true).isEmpty())
    }

    @Test
    fun sipSwap_confirmationForOtherLeg_ignoredUntilOwnSignal() {
        val token = registerSipSwap()

        assertTrue(tracker.onSipHoldConfirmed("sip-2", hold = true).isEmpty())
        assertTrue(tracker.isPending(token))

        assertEquals(1, toggleActions(tracker.onSipHoldConfirmed("sip-1", hold = true)).size)
    }

    @Test
    fun sipSwap_expiryForOtherLeg_doesNotCancelOwnPending() {
        val token = registerSipSwap()

        tracker.onSipHoldExpired("sip-2")

        assertTrue(tracker.isPending(token))
        assertEquals(1, toggleActions(tracker.onSipHoldConfirmed("sip-1", hold = true)).size)
    }

    @Test
    fun sipSwap_resumeConfirmation_abortsWithoutToggling() {
        val token = registerSipSwap()

        // The in-flight op resolved as a resume, not a hold: swap is aborted.
        assertTrue(tracker.onSipHoldConfirmed("sip-1", hold = false).isEmpty())
        assertFalse(tracker.isPending(token))
    }

    @Test
    fun sipSwap_timeout_abortsWithoutToggling() {
        val token = registerSipSwap()
        val allActions = mutableListOf<CrossTransportHoldTracker.Action>()

        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS - 100L
        allActions += tracker.expireIfTimedOut(token, now)
        assertTrue(tracker.isPending(token))

        now += 200L
        allActions += tracker.expireIfTimedOut(token, now)
        assertFalse(tracker.isPending(token))

        // Abort is observable as a whole sequence: expiry emits no toggle,
        // and the late confirmation afterwards emits none either.
        allActions += tracker.onSipHoldConfirmed("sip-1", hold = true)
        assertEquals(0, toggleActions(allActions).size)
    }

    @Test
    fun sipSwap_doubleRegisterWhilePending_singleToggle() {
        val first = registerSipSwap()
        val second = registerSipSwap()

        assertEquals(first, second)
        assertEquals(1, toggleActions(tracker.onSipHoldConfirmed("sip-1", hold = true)).size)
    }

    @Test
    fun sipSwap_explicitCancelOnSyncRefusal_neverToggles() {
        val token = registerSipSwap()
        tracker.cancel(token)

        assertTrue(tracker.onSipHoldConfirmed("sip-1", hold = true).isEmpty())
    }

    @Test
    fun sipSwap_trackedCellularLegVanishes_dropsWithoutToggling() {
        val token = registerSipSwap()

        // Cellular leg ended while the SIP hold is still in flight: the
        // continuation is dropped, and the hold confirmation toggles nothing.
        assertTrue(tracker.onCellularSnapshot(null, null).isEmpty())
        assertFalse(tracker.isPending(token))
        assertEquals(0, toggleActions(tracker.onSipHoldConfirmed("sip-1", hold = true)).size)
    }

    @Test
    fun sipSwap_otherCellularLegBecomesPrimary_dropsWithoutToggling() {
        val token = registerSipSwap()

        // A different cellular call replaced the tracked one: never toggle it.
        assertTrue(tracker.onCellularSnapshot("cell-2", CallPhase.ACTIVE).isEmpty())
        assertFalse(tracker.isPending(token))
        assertEquals(0, toggleActions(tracker.onSipHoldConfirmed("sip-1", hold = true)).size)
    }

    @Test
    fun sipSwap_sameCellularLegSnapshot_keepsPending() {
        val token = registerSipSwap()

        assertTrue(tracker.onCellularSnapshot("cell-1", CallPhase.ACTIVE).isEmpty())
        assertTrue(tracker.isPending(token))
        assertEquals(1, toggleActions(tracker.onSipHoldConfirmed("sip-1", hold = true)).size)
    }

    // ------------------------------------------------ Cellular-primary swap

    @Test
    fun cellSwap_observedOnHold_resumesSipOnce() {
        registerCellSwap()

        val actions = tracker.onCellularSnapshot("cell-1", CallPhase.ON_HOLD)

        assertEquals(1, actions.count { it.kind == CrossTransportHoldTracker.ActionKind.RESUME_SIP })
        assertEquals("sip-1", actions.single().sipCallId)
        assertTrue(tracker.onCellularSnapshot("cell-1", CallPhase.ON_HOLD).isEmpty())
    }

    @Test
    fun cellSwap_stillActive_snapshotDoesNotResume() {
        val token = registerCellSwap()

        assertTrue(tracker.onCellularSnapshot("cell-1", CallPhase.ACTIVE).isEmpty())
        assertTrue(tracker.isPending(token))
    }

    @Test
    fun cellSwap_otherCellularLegOnHold_doesNotResume() {
        val token = registerCellSwap()

        assertTrue(tracker.onCellularSnapshot("cell-2", CallPhase.ON_HOLD).isEmpty())
        assertTrue(tracker.isPending(token))
    }

    @Test
    fun cellSwap_trackedLegVanishes_clearsWithoutResuming() {
        val token = registerCellSwap()

        assertTrue(tracker.onCellularSnapshot(null, null).isEmpty())
        assertFalse(tracker.isPending(token))
    }

    @Test
    fun cellSwap_timeout_neverResumesSip() {
        val token = registerCellSwap()
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS

        assertTrue(tracker.expireIfTimedOut(token, now).isEmpty())
        assertFalse(tracker.isPending(token))
        // A much later manual hold must not resurrect the timed-out swap.
        assertTrue(tracker.onCellularSnapshot("cell-1", CallPhase.ON_HOLD).isEmpty())
    }

    // ------------------------------------------------ Outgoing cellular dial

    @Test
    fun outgoingCellular_sipHoldExpiry_rollsBackDial() {
        registerOutgoingCellular(baselineCell = "cell-old")

        val actions = tracker.onSipHoldExpired("sip-1")

        assertEquals(1, actions.size)
        assertEquals(CrossTransportHoldTracker.ActionKind.ROLLBACK_CELLULAR_DIAL, actions.single().kind)
        assertEquals("cell-old", actions.single().baselineCellularCallId)
    }

    @Test
    fun outgoingCellular_sipHoldTimeout_rollsBackDial() {
        val token = registerOutgoingCellular()
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS

        val actions = tracker.expireIfTimedOut(token, now)

        assertEquals(
            listOf(CrossTransportHoldTracker.ActionKind.ROLLBACK_CELLULAR_DIAL),
            actions.map { it.kind }
        )
    }

    @Test
    fun outgoingCellular_sipHoldConfirmed_clearsWithoutRollback() {
        registerOutgoingCellular()

        assertTrue(tracker.onSipHoldConfirmed("sip-1", hold = true).isEmpty())
        // And a later expiry for another reason finds nothing to roll back.
        assertTrue(tracker.onSipHoldExpired("sip-1").isEmpty())
    }

    @Test
    fun outgoingCellular_resumeConfirmed_rollsBackDial() {
        registerOutgoingCellular()

        val actions = tracker.onSipHoldConfirmed("sip-1", hold = false)

        assertEquals(
            listOf(CrossTransportHoldTracker.ActionKind.ROLLBACK_CELLULAR_DIAL),
            actions.map { it.kind }
        )
    }

    @Test
    fun outgoingCellular_reentrantConfirmation_clearsContingency() {
        // Register-before-issue order: confirmation settles inside setSipHold
        // (ConfirmedWhileInFlight) before the dial is even placed; the
        // contingency must already be cleared so no rollback can follow.
        registerOutgoingCellular()

        assertTrue(tracker.onSipHoldConfirmed("sip-1", hold = true).isEmpty())
        assertTrue(tracker.onSipHoldExpired("sip-1").isEmpty())
    }

    @Test
    fun outgoingCellular_snapshotBindsDialedLeg_forRollbackTargeting() {
        val token = registerOutgoingCellular(baselineCell = "cell-old")

        // The dial appears only after registration, as the new primary; the
        // continuation binds its id so rollback can only target that leg.
        assertTrue(tracker.onCellularSnapshot("cell-dialed", CallPhase.DIALING).isEmpty())
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS

        val rollback = tracker.expireIfTimedOut(token, now).single()
        assertEquals(CrossTransportHoldTracker.ActionKind.ROLLBACK_CELLULAR_DIAL, rollback.kind)
        assertEquals("cell-dialed", rollback.cellularCallId)
        assertEquals("cell-old", rollback.baselineCellularCallId)
    }

    @Test
    fun outgoingCellular_replacementAfterBind_neverRetargetsRollback() {
        val token = registerOutgoingCellular()
        tracker.onCellularSnapshot("cell-dialed", CallPhase.DIALING)

        // The dialed leg is replaced: the tracked id must not follow the
        // replacement, so the executor (which matches on it) skips.
        tracker.onCellularSnapshot("cell-replacement", CallPhase.DIALING)
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS

        assertEquals("cell-dialed", tracker.expireIfTimedOut(token, now).single().cellularCallId)
    }

    @Test
    fun outgoingCellular_baselineOrIncomingSnapshot_doesNotBind() {
        val baselineToken = registerOutgoingCellular(baselineCell = "cell-old")
        // A pre-existing leg staying primary is never the contingent dial.
        tracker.onCellularSnapshot("cell-old", CallPhase.ACTIVE)
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS
        assertNull(tracker.expireIfTimedOut(baselineToken, now).single().cellularCallId)

        val incomingToken = registerOutgoingCellular()
        // A ringing incoming call is not the outgoing dial either.
        tracker.onCellularSnapshot("cell-incoming", CallPhase.INCOMING)
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS
        assertNull(tracker.expireIfTimedOut(incomingToken, now).single().cellularCallId)
    }

    // ------------------------------------------------ Outgoing SIP dial

    @Test
    fun outgoingSip_timeout_cancelsSipDial() {
        val token = registerOutgoingSip(baselineSip = null)
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS

        val actions = tracker.expireIfTimedOut(token, now)

        assertEquals(1, actions.size)
        assertEquals(CrossTransportHoldTracker.ActionKind.CANCEL_SIP_OUTGOING, actions.single().kind)
        assertEquals("cell-1", actions.single().cellularCallId)
    }

    @Test
    fun outgoingSip_observedOnHold_clearsWithoutCancel() {
        registerOutgoingSip()

        assertTrue(tracker.onCellularSnapshot("cell-1", CallPhase.ON_HOLD).isEmpty())
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS * 2
        assertTrue(tracker.onCellularSnapshot("cell-1", CallPhase.ON_HOLD).isEmpty())
    }

    @Test
    fun outgoingSip_lateOnHoldAfterTimeout_doesNotResurrect() {
        val token = registerOutgoingSip()
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS
        tracker.expireIfTimedOut(token, now)

        assertTrue(tracker.onCellularSnapshot("cell-1", CallPhase.ON_HOLD).isEmpty())
    }

    @Test
    fun outgoingSip_cellularLegVanishes_clearsWithoutCancel() {
        val token = registerOutgoingSip()

        assertTrue(tracker.onCellularSnapshot(null, null).isEmpty())
        assertFalse(tracker.isPending(token))
    }

    // ------------------------------------------------ shared

    @Test
    fun sipLegEnd_dropsPendingWithoutActing() {
        val token = registerSipSwap()

        tracker.onSipCallEnded("sip-1")

        assertFalse(tracker.isPending(token))
        assertTrue(tracker.onSipHoldConfirmed("sip-1", hold = true).isEmpty())
    }

    // ------------------------------------------------- #1056 SIP+SIP swap

    private fun registerSipSipSwap(): Long = tracker.register(
        kind = CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_SIP_RESUME,
        sipCallId = "sip-a",
        cellularCallId = null,
        secondarySipCallId = "sip-b"
    )

    @Test
    fun hasPendingKind_tracksSipSwapLifecycle() {
        val token = registerSipSipSwap()

        assertTrue(tracker.hasPendingKind(CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_SIP_RESUME))
        assertFalse(tracker.hasPendingKind(CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE))

        tracker.onSipHoldConfirmed("sip-a", hold = true)

        assertFalse(tracker.hasPendingKind(CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_SIP_RESUME))
        assertFalse(tracker.isPending(token))
    }

    @Test
    fun sipSipSwap_confirmedHold_resumesSecondaryLeg() {
        val token = registerSipSipSwap()

        val actions = tracker.onSipHoldConfirmed("sip-a", hold = true)

        assertEquals(1, actions.size)
        // #1064 unified contract: RESUME_OTHER_SIP carries held leg + target;
        // the executor brings the target to front (mute carries) then resumes.
        assertEquals(CrossTransportHoldTracker.ActionKind.RESUME_OTHER_SIP, actions[0].kind)
        assertEquals("sip-a", actions[0].sipCallId)
        assertEquals("sip-b", actions[0].secondarySipCallId)
        assertFalse(tracker.isPending(token))
    }

    @Test
    fun sipSipSwap_resumeSignalAndExpiry_doNotResume() {
        val token = registerSipSipSwap()

        // A resume (hold=false) confirmation for the tracked leg is not
        // the swap trigger; the registration is consumed without acting.
        assertTrue(tracker.onSipHoldConfirmed("sip-a", hold = false).isEmpty())
        assertFalse(tracker.isPending(token))

        val token2 = registerSipSipSwap()
        now += CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS + 1
        assertTrue(tracker.expireIfTimedOut(token2, now).isEmpty())
        assertFalse(tracker.isPending(token2))
        // Late confirmation after expiry is a no-op.
        assertTrue(tracker.onSipHoldConfirmed("sip-a", hold = true).isEmpty())
    }

    @Test
    fun sipSipSwap_secondaryLegEnded_dropsRegistration() {
        val token = registerSipSipSwap()

        tracker.onSipCallEnded("sip-b")

        assertFalse(tracker.isPending(token))
        assertTrue(tracker.onSipHoldConfirmed("sip-a", hold = true).isEmpty())
    }

    @Test
    fun sipSipSwap_doubleRegister_returnsSameToken() {
        assertEquals(registerSipSipSwap(), registerSipSipSwap())
    }

    @Test
    fun swapAndOutgoingContingenciesOnSameSipHold_resolveTogether() {
        registerSipSwap()
        registerOutgoingCellular(baselineCell = "cell-old")

        // One confirmation completes the swap toggle and clears the dial
        // contingency (no rollback of a dial the confirmed hold now allows).
        val actions = tracker.onSipHoldConfirmed("sip-1", hold = true)

        assertEquals(1, toggleActions(actions).size)
        assertTrue(actions.none { it.kind == CrossTransportHoldTracker.ActionKind.ROLLBACK_CELLULAR_DIAL })
    }
}
