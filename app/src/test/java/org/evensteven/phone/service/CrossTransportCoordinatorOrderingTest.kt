package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.model.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #462 coordinator wiring regressions for the cross-transport contract.
 *
 * A JVM source regression is used because `UnifiedCallCoordinator` needs an
 * Android runtime and this module only ships JUnit for host tests
 * (precedent: EngineSwitchSynchronizationTest). Behavioural sequences live in
 * CrossTransportHoldTrackerTest; these pins prove the coordinator actually
 * feeds that tracker from every relevant site, in the required order:
 *  - register BEFORE issuing a hold, so reentrant confirmation completes it;
 *  - BOTH SIP confirmation paths (async signal + ConfirmedWhileInFlight)
 *    feed onSipHoldConfirmed (caveat#1 bypass);
 *  - resolveHoldExpiry feeds onSipHoldExpired scoped to the expired leg;
 *  - a pending SIP hold (WAIT_SIP_HOLD) registers and never toggles cellular;
 *  - outgoing dials register their contingency before acting, and failure
 *    exits cancel it instead of leaving a stale rollback armed.
 */
class CrossTransportCoordinatorOrderingTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    private fun resumeSipBranch(): String = section(
        "private fun executeCrossTransportActions",
        "private fun scheduleCrossTransportTimeout"
    )
        .substringAfter("CrossTransportHoldTracker.ActionKind.RESUME_SIP ->")
        .substringBefore("CrossTransportHoldTracker.ActionKind.ROLLBACK_CELLULAR_DIAL")

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue(
            "$label: '$first' must precede '$second'",
            firstAt < secondAt
        )
    }

    @Test
    fun sipPrimarySwap_registersBeforeIssuingHold_andWaitNeverToggles() {
        val swap = section(
            "UnifiedCallActionPlanner.SwapAction.SIP_HOLD_CELLULAR_TOGGLE ->",
            "UnifiedCallActionPlanner.SwapAction.NONE"
        )
        // HOLD_SIP_FIRST branch only (not the earlier WAIT registration):
        // registration (and its timeout) precede setSipHold so a reentrant
        // ConfirmedWhileInFlight finds the continuation armed.
        val holdBranch = swap.substringAfter("Step.HOLD_SIP_FIRST ->").substringBefore("else -> Unit")
        assertBefore(
            holdBranch,
            "Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE",
            "if (!setSipHold(primary.callId, true))",
            "sip-primary HOLD_SIP_FIRST branch"
        )
        // WAIT_SIP_HOLD (unconfirmed hold) registers only: the toggle call in
        // this branch must stay inside TOGGLE_CELLULAR, before WAIT's branch.
        val waitBranch = swap.substringAfter("Step.WAIT_SIP_HOLD ->").substringBefore("Step.HOLD_SIP_FIRST")
        assertTrue("WAIT branch must register the continuation", waitBranch.contains("crossTransportHolds.register"))
        assertTrue(
            "WAIT branch must never toggle cellular on an unconfirmed hold",
            !waitBranch.contains("cellularCallManager.toggleHold()")
        )
        assertTrue(
            "TOGGLE branch remains the only immediate toggle",
            swap.substringBefore("Step.WAIT_SIP_HOLD").contains("cellularCallManager.toggleHold()")
        )
    }

    @Test
    fun bothSipConfirmationPaths_feedTheTracker() {
        val reentrant = section(
            "is HoldOutcome.ConfirmedWhileInFlight ->",
            "is HoldOutcome.Expired ->"
        )
        assertTrue(
            "ConfirmedWhileInFlight must complete cross-transport continuations (caveat#1)",
            reentrant.contains("crossTransportHolds.onSipHoldConfirmed(issue.callId, outcome.hold)")
        )
        val signal = section(
            "override fun onSipLocalHoldChanged",
            "private fun publishConfirmedLocalHold"
        )
        assertTrue(
            "async signal must complete cross-transport continuations",
            signal.contains("crossTransportHolds.onSipHoldConfirmed(callKey, signal.hold)")
        )
    }

    @Test
    fun holdExpiry_feedsScopedTrackerExpiry() {
        val expiry = section(
            "private fun resolveHoldExpiry",
            "override fun onSipLocalHoldChanged"
        )
        assertTrue(
            "expiry must cancel/roll back continuations scoped to the expired leg",
            expiry.contains("crossTransportHolds.onSipHoldExpired(expiry.callId)")
        )
    }

    @Test
    fun outgoingCellular_registersBeforeHold_andCancelsOnRefusalAndFailedPlacement() {
        val dial = section(
            "is RouteDecision.PlaceCellularCall ->",
            "is RouteDecision.PlaceEmergencyCellular ->"
        )
        assertBefore(
            dial,
            "Kind.SIP_HOLD_FOR_CELLULAR_DIAL",
            "setSipHold(sipToHold.callId, true)",
            "outgoing cellular"
        )
        assertTrue(
            "refused SIP hold must cancel the contingency",
            dial.contains("crossTransportHolds.cancel(token)")
        )
        assertTrue(
            "unplaced cellular dial must cancel the contingency",
            dial.contains("crossTransportHolds.cancel(it)")
        )
    }

    @Test
    fun outgoingSip_registersBeforeToggle_andFailureExitsCancel() {
        val dial = section(
            "is RouteDecision.PlaceSipCall ->",
            "fun formatRouteError"
        )
        assertBefore(
            dial,
            "Kind.CELLULAR_HOLD_FOR_SIP_DIAL",
            "cellularCallManager.toggleHold()",
            "outgoing SIP"
        )
        // Exactly the three post-registration failure exits cancel the
        // contingency (emergency-bypass start failure, pending-register
        // refusal, Telecom-fallback start failure); the two pre-registration
        // Blocked returns (busy gates) must not count toward this.
        val cancels = dial.split("cancelOutgoingSipHoldContingency(outgoingSipHoldToken)").size - 1
        assertTrue(
            "expected exactly 3 post-registration failure exits to cancel, saw $cancels",
            cancels == 3
        )
        val helper = section(
            "private fun cancelOutgoingSipHoldContingency",
            "private fun resolveHoldExpiry"
        )
        assertTrue(
            "cancel helper must resume a cellular leg left ON_HOLD by the failed dial",
            helper.contains("cell?.phase == CallPhase.ON_HOLD") && helper.contains("cellularCallManager.toggleHold()")
        )
    }

    @Test
    fun snapshotCollector_feedsTracker_beforeAutoResumeOnEnd() {
        assertBefore(
            source,
            "crossTransportHolds.onCellularSnapshot(cell?.callId, cell?.phase)",
            "resumeSipAfterCellularEnd",
            "snapshot collector"
        )
    }

    @Test
    fun cellularToggle_revalidatesTrackedLegBeforeToggling() {
        val executor = section(
            "private fun executeCrossTransportActions",
            "private fun scheduleCrossTransportTimeout"
        )
        val toggle = executor
            .substringAfter("CrossTransportHoldTracker.ActionKind.TOGGLE_CELLULAR ->")
            .substringBefore("CrossTransportHoldTracker.ActionKind.RESUME_SIP")
        assertBefore(toggle, "snapshot.value.primary", "cellularCallManager.toggleHold()", "toggle executor")
        assertTrue(
            "toggle must be scoped to the tracked cellular call id",
            toggle.contains("current?.callId == action.cellularCallId")
        )
        assertTrue(
            "a mismatched target must not toggle",
            toggle.indexOf("cellularCallManager.toggleHold()") >
                toggle.indexOf("current?.callId == action.cellularCallId")
        )
    }

    @Test
    fun waitingSipResume_checksForASimCallFirst() {
        val resume = resumeSipBranch()
        assertBefore(resume, "simCallEngaged()", "setSipHold(it, false)", "resume executor")
        // #1551 polarity pin: source order alone passes an inverted condition, so
        // the skip log must sit inside the guarded branch before the else and the
        // resume only after it, and the tracked-calls seam must not be negated.
        val skipAt = resume.indexOf("cross_transport_resume_skipped")
        val elseAt = resume.indexOf("else")
        val resumeAt = resume.indexOf("setSipHold(it, false)")
        assertTrue("skip log missing", skipAt >= 0)
        assertTrue("else missing", elseAt >= 0)
        assertTrue("resume missing", resumeAt >= 0)
        assertTrue("skip log must precede the else", skipAt < elseAt)
        assertTrue("resume must follow the else", resumeAt > elseAt)
        assertFalse("tracked-calls seam must not be negated", resume.contains("!simCallEngaged()"))
    }

    @Test
    fun waitingSipResume_consultsTrackedSimCallsNotSnapshotPrimaryOnly() {
        val resume = resumeSipBranch()
        // #1551 review blocker: an engaged SIM call hidden by a ringing primary
        // (call-waiting secondary) or screened out completely (quiet/hidden) must
        // still block the waiting resume, so the guard consults the tracked-calls
        // seam over raw calls, not snapshot primary only.
        assertTrue(
            "tracked-calls seam must gate the resume",
            resume.contains("cellularCallManager.simCallEngaged()")
        )
        assertBefore(
            resume,
            "cellularCallManager.simCallEngaged()",
            "setSipHold(it, false)",
            "tracked-calls seam before resume"
        )
        assertTrue(
            "skip must be logged when the resume is dropped",
            resume.contains("cross_transport_resume_skipped")
        )
    }

    @Test
    fun onlyATalkingOrDialledSimCallBlocksASipResume() {
        val blocking = setOf(CallPhase.DIALING, CallPhase.CONNECTING, CallPhase.ACTIVE)
        for (phase in CallPhase.values()) {
            assertEquals(
                "$phase",
                phase in blocking,
                UnifiedCallActionPlanner.CrossTransportSwapPolicy.simCallBlocksSipResume(phase)
            )
        }
        assertFalse(UnifiedCallActionPlanner.CrossTransportSwapPolicy.simCallBlocksSipResume(null))
    }

    @Test
    fun rollbackCellularDial_revalidatesTrackedLegBeforeHangup() {
        val executor = section(
            "private fun executeCrossTransportActions",
            "private fun scheduleCrossTransportTimeout"
        )
        val rollback = executor
            .substringAfter("CrossTransportHoldTracker.ActionKind.ROLLBACK_CELLULAR_DIAL ->")
            .substringBefore("CrossTransportHoldTracker.ActionKind.CANCEL_SIP_OUTGOING")
        assertBefore(
            rollback,
            "snapshot.value.primary",
            "cellularCallManager.hangup",
            "rollback executor"
        )
        assertTrue(
            "rollback must be scoped to the tracked contingent leg",
            rollback.contains("current.callId == action.cellularCallId")
        )
        assertTrue(
            "rollback must still exclude the baseline leg",
            rollback.contains("current.callId != action.baselineCellularCallId")
        )
        assertTrue(
            "a mismatched target must log a skip",
            rollback.contains("cross_transport_rollback_cellular_dial_skipped")
        )
        assertTrue(
            "a mismatched target must not hang up",
            rollback.indexOf("cellularCallManager.hangup") >
                rollback.indexOf("current.callId == action.cellularCallId")
        )
    }

    @Test
    fun timeouts_areScheduledForContingencies() {
        // Swap and both outgoing paths arm the shared confirm-window timeout;
        // the scheduler re-observes the snapshot before expiring so a raced
        // ON_HOLD still counts as confirmation.
        val scheduled = source.split("scheduleCrossTransportTimeout(token)").size - 1
        assertTrue("expected registrations to arm timeouts, saw $scheduled", scheduled >= 4)
        val scheduler = section(
            "private fun scheduleCrossTransportTimeout",
            "private fun cancelOutgoingSipHoldContingency"
        )
        assertBefore(
            scheduler,
            "onCellularSnapshot(snap.primary?.callId, snap.primary?.phase)",
            "expireIfTimedOut(token",
            "cross-transport timeout scheduler"
        )
    }

    // --- #532 follow-up: video-upgrade rejection bookkeeping ---------------
    @Test
    fun sipVideoRejectionIsNotOverwrittenByTheOptimisticToggle() {
        // The engine may invoke onSipVideoUpgradeRejected synchronously inside
        // setVideoEnabled/respondToRemoteVideoUpgrade; the optimistic commit
        // afterwards must then be skipped (token invalidated by the callback).
        for ((start, end, engineCall) in listOf(
            Triple("fun toggleSipVideo()", "fun respondToRemoteVideoUpgrade", "engine?.setVideoEnabled"),
            Triple(
                "fun respondToRemoteVideoUpgrade", "fun switchSipCamera",
                "engine?.respondToRemoteVideoUpgrade"
            )
        )) {
            val toggle = section(start, end)
            assertBefore(toggle, "val seq = videoToggles.begin", engineCall, start)
            assertBefore(toggle, engineCall, "_sipActiveCall.value = SipCallTransitions.commitVideoChoice(_sipActiveCall.value, result.info)", start)
            val commit = toggle.indexOf("_sipActiveCall.value = SipCallTransitions.commitVideoChoice(_sipActiveCall.value, result.info)")
            assertTrue(
                "$start: optimistic commit must be gated by the sequence token",
                toggle.lastIndexOf("if (videoToggles.isCurrent(info.callId, seq))", commit) in 0 until commit
            )
            // Resolve the attempt after the guarded write (a no-op when a
            // synchronous rejection already consumed it).
            assertBefore(
                toggle, "_sipActiveCall.value = SipCallTransitions.commitVideoChoice(_sipActiveCall.value, result.info)",
                "videoToggles.commit(info.callId, seq)", start
            )
        }
        val reject = section(
            "override fun onSipVideoUpgradeRejected", "override fun onRemoteHoldChanged"
        )
        // Ended calls are dropped before any bookkeeping; consumeRejection
        // returns null for a duplicate or a superseded attempt and the early
        // return keeps that rejection silent (no notice, no revert).
        assertTrue(reject.contains("sipCallById(callKey) == null"))
        assertTrue(reject.contains("videoToggles.consumeRejection(callKey) ?: return"))
        // No unconditional sequence reinsertion or capture removal remains.
        assertTrue(!reject.contains("videoToggleSeq["))
        assertTrue(!reject.contains("preToggleLocalVideo"))
        assertTrue(reject.contains("videoUpgradeFailed(current, callKey, previousLocal, reason)"))
        // Issue #595: a mid-call video-upgrade rejection must not drive
        // the Strict-routing dialog; the only user-facing notice is the
        // #532 VideoFailureBanner via videoUpgradeFailed above.
        assertTrue(Regex("_lastCallError\\.value =").findAll(reject).count() == 0)
    }

    @Test
    fun sipCallEndClearsThePendingVideoToggle() {
        val clear = section("private fun clearSipActiveCall", "crossTransportHolds.onSipCallEnded")
        assertTrue(clear.contains("videoToggles.clear(callKey)"))
    }
}
