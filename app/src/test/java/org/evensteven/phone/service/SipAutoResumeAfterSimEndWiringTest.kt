package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #827 GAP 4 - target file: app/src/test/java/org/evensteven/phone/service/
 * SipAutoResumeAfterSimEndWiringTest.kt (new; beside CrossTransportCoordinatorOrderingTest.kt).
 *
 * The acceptance audit gap: no integration test that SIP auto-resumes
 * (setSipHold(false)) when the SIM call that held it ends - in particular when the
 * SIP call was parked by the app itself (sipParkedByApp) for that answered SIM call.
 * Only the pure predicate CrossTransportSwapPolicy.resumeSipAfterCellularEnd is
 * unit-tested (app/src/test/java/org/evensteven/phone/service/CrossTransportSwapRegressionTest.kt
 * cellularEnded_resumesOnlyHeldSip) and cellularCallHoldingSip in
 * app/src/test/java/org/evensteven/phone/service/ScreenedIncomingTest.kt;
 * CrossTransportCoordinatorOrderingTest.snapshotCollector_feedsTracker_beforeAutoResumeOnEnd
 * pins only that the tracker is fed before the predicate - never that the collector
 * actually issues setSipHold(sip.callId, false) with the right wiring.
 *
 * JVM source pins (precedent CrossTransportCoordinatorOrderingTest.kt): the
 * coordinator cannot run in a unit test.
 */
class SipAutoResumeAfterSimEndWiringTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val collector: String = coordinator
        .substringAfter("cellularCallManager.snapshot.collect { snap ->")
        .substringBefore("// Strictly validate persisted line whenever SIMs or SIP accounts change.")

    private fun window(from: String, to: String): String =
        collector.substringAfter(from).substringBefore(to)

    // -- the auto-resume is wired into the snapshot collector -----------------

    @Test
    fun theHoldingSimCallsEndResumesTheHeldSipCall() {
        val sipRead = window("val sip = _sipActiveCall.value", "\n                }")
        assertTrue(
            "resume must be gated by the pure predicate with the cellularEnded wiring",
            sipRead.contains("UnifiedCallActionPlanner.CrossTransportSwapPolicy.resumeSipAfterCellularEnd(")
        )
        assertTrue("cellularEnded must come from the holding-call bookkeeping",
            sipRead.contains("cellularEnded = previousHoldingId != null && holdingSip == null"))
        assertTrue("sipIsOnHold must read the live SIP call", sipRead.contains("sipIsOnHold = sip.isOnHold"))
        assertTrue("the guard must keep sip != null", sipRead.contains("sip != null &&"))
        assertTrue("the resume must target the live SIP primary", sipRead.contains("setSipHold(sip.callId, false)"))
        assertFalse("auto-resume must not hold", sipRead.contains("setSipHold(sip.callId, true)"))
    }

    @Test
    fun theHoldingCallIsReadFromEverySnapshotSoARingingSimNeverArmsIt() {
        assertTrue("previous holding id must come from cellularCallHoldingSip",
            collector.contains("val holdingSip = cellularCallHoldingSip(cell)"))
        assertTrue("the id is carried across snapshots",
            collector.contains("val previousHoldingId = lastHoldingSipId"))
        assertTrue(collector.contains("lastHoldingSipId = holdingSip?.callId"))
        // cellularCallHoldingSip excludes INCOMING/RINGING (ScreenedIncomingTest),
        // so a SIM call that only rings never arms previousHoldingId and its end
        // must not resume SIP: the wiring must not bypass the predicate.
        val ended = window("cellularEnded = previousHoldingId != null && holdingSip == null", "setSipHold(sip.callId, false)")
        assertFalse("cellularEnded must stay the predicate's inputs, not a re-derived phase check",
            ended.contains("cell?.phase"))
    }

    // -- the app-parked bookkeeping never blocks the resume -------------------

    @Test
    fun anAppParkedSipCallStillAutoResumesWhenItsSimCallEnds() {
        val resume = window("resumeSipAfterCellularEnd(", "setSipHold(sip.callId, false)")
        assertFalse("sipParkedByApp must not gate the auto-resume",
            resume.contains("sipParkedByApp"))
        assertFalse("the user-park reset must not sit between guard and resume",
            resume.contains("sipParkedByApp = null"))
    }

    @Test
    fun talkingAgainClearsTheAppParkMarkerBeforeTheRingSync() {
        val collector2 = coordinator
            .substringAfter("incomingRing.setSource(RingTransport.SIP, ::sipRingCalls)")
            .substringBefore("scope.launch { _sipSecondaryLeg.collect { incomingRing.sync() } }")
        assertTrue("resume to IDLE must forget the app park",
            collector2.contains("if (call?.localHold == LocalHoldState.IDLE && call.callId == sipParkedByApp &&"))
        assertTrue(collector2.contains("pendingHolds.pendingFor(call.callId) == null"))
        assertTrue(
            "the marker clears before the ring decision re-runs",
            collector2.indexOf("sipParkedByApp = null") < collector2.indexOf("incomingRing.sync()")
        )
    }

    // -- the answer-time park inside the same collector ------------------------

    @Test
    fun anOutsideAnswerParksSipBeforeThePhaseIsCommitted() {
        val transition = window("isCellularAnswerTransition(lastCellularPhase, cell.phase)", "lastCellularPhase = cell?.phase")
        assertTrue("outside answers park SIP in the snapshot transition",
            transition.contains("pauseActiveSipCallIfAny()"))
        assertTrue(
            "the park runs before the phase is committed for the next snapshot",
            collector.indexOf("pauseActiveSipCallIfAny()") < collector.indexOf("lastCellularPhase = cell?.phase")
        )
        val order = window("executeCrossTransportActions(", "val sip = _sipActiveCall.value")
        assertTrue(
            "tracker feed precedes the auto-resume read of the SIP call",
            order.contains("crossTransportHolds.onCellularSnapshot(cell?.callId, cell?.phase)")
        )
    }
}
