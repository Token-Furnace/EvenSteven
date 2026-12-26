package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #827 GAP 5 - target file: app/src/test/java/org/evensteven/phone/service/
 * QuietSimAnswerParkResumeWiringTest.kt (new; beside ScreenedIncomingTest.kt).
 *
 * The acceptance audit gap: no end-to-end test for a quiet/screened SIM call
 * answered on watch/headset beside an active SIP call (park then resume flow).
 * Pieces exist in isolation: ScreenedRinging.onAnswered in
 * app/src/test/java/org/evensteven/phone/telecom/ScreenedSimCallsTest.kt,
 * isCellularAnswerTransition/cellularCallHoldingSip in ScreenedIncomingTest.kt,
 * shouldPauseSipOnCellularAnswer in UnifiedCallComposerTest.kt, and the pure
 * resumeSipAfterCellularEnd in CrossTransportSwapRegressionTest.kt - but the chain
 * quiet-ring -> outside answer -> park SIP (app-parked) -> SIM ends -> auto-resume
 * is never pinned across CellularCallManager + UnifiedCallCoordinator.
 *
 * JVM source pins (precedent SipMuteOrigin1178Test.kt): both classes need an
 * Android runtime; the wiring order is pinned deterministically.
 */
class QuietSimAnswerParkResumeWiringTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val cellular: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun section(source: String, start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    // -- while the quiet call only rings, SIP stays live -----------------------

    @Test
    fun aRingingQuietSimCallNeverParksTheActiveSipCall() {
        val onAdded = section(cellular, "val isIncoming = call.stateCompat() == Call.STATE_RINGING", "refreshState()")
        assertTrue("the ring decision must run for the incoming call", onAdded.contains("incomingRing.sync()"))
        assertTrue("quiet calls skip the glyph but still sync", onAdded.contains("glyphManager.startIncomingRing("))
        assertFalse("ring time must not park SIP", onAdded.contains("onCellularAnsweredWhileSipActive()"))
        assertFalse("ring time must not hold SIP", onAdded.contains("setSipHold("))
    }

    // -- the watch/headset answer parks SIP exactly once -----------------------

    @Test
    fun aQuietCallAnsweredOutsideTheAppParksSipInRefreshStateBeforeRetiring() {
        val answered = section(
            cellular,
            "val answeredQuietly = calls.filter {",
            "val topLevel = topLevelCalls().filterNot {"
        )
        assertTrue("only answered quiet calls count", answered.contains("it.stateCompat() in ANSWERED_STATES && screened.onAnswered(it)"))
        assertTrue("the quiet answer must make SIP make way", answered.contains("if (answeredQuietly.isNotEmpty()) onCellularAnsweredWhileSipActive()"))
        assertTrue(
            "the park fires before the retired calls are released",
            answered.indexOf("onCellularAnsweredWhileSipActive()") < answered.indexOf("val retired = calls.filter {")
        )
    }

    @Test
    fun theQuietAnswerCallbackIsWiredToTheParkInTheCoordinator() {
        val wiring = section(coordinator, "onCellularAnsweredWhileSipActive = ", ",")
        assertTrue("the callback must park the active SIP call", wiring.contains("{ pauseActiveSipCallIfAny() }"))
    }

    @Test
    fun anOutsideAnswerOnTheSnapshotAlsoParksSipBeforeThePhaseCommit() {
        val transition = section(
            coordinator,
            "if (cell != null && cell.callId == previousId &&",
            "lastCellularPhase = cell?.phase"
        )
        assertTrue("ringing->ACTIVE for the same call parks SIP", transition.contains("isCellularAnswerTransition(lastCellularPhase, cell.phase)"))
        assertTrue(transition.contains("pauseActiveSipCallIfAny()"))
    }

    // -- the park itself, app-parked -------------------------------------------

    @Test
    fun theParkMarksTheCallAsAppParkedOnlyWhenItSucceedsAndIsNotTheUsers() {
        val park = section(coordinator, "private fun pauseActiveSipCallIfAny() {", "// #831: the second half of leaving Bluetooth;")
        assertTrue("only a live, unheld SIP call parks", park.contains("UnifiedCallActionPlanner.shouldPauseSipOnCellularAnswer(sip.phase, sip.isOnHold)"))
        assertTrue("the user's own pending hold is detected before parking",
            park.contains("val userIsParkingIt = sip.localHold == LocalHoldState.PENDING_HOLD && sipParkedByApp != sip.callId"))
        assertTrue(
            "the marker is set only when the hold succeeded and is not the user's",
            park.contains("if (setSipHold(sip.callId, true) && !userIsParkingIt) sipParkedByApp = sip.callId")
        )
    }

    // -- decline / give-up of the waiting call leaves SIP untouched -------------

    @Test
    fun decliningTheQuietCallNeverParksOrResumesSip() {
        val decline = section(coordinator, "fun declineCurrentOrById(", "fun hangupCurrentOrById(")
        val cellularBranch = decline.substringAfter("CallTransportType.CELLULAR ->").substringBefore("CallTransportType.SIP ->")
        assertTrue("decline dispatches to cellular", cellularBranch.contains("cellularCallManager.decline(callId)"))
        assertFalse("decline must not park SIP", cellularBranch.contains("pauseActiveSipCallIfAny()"))
        assertFalse("decline must not hold SIP", cellularBranch.contains("setSipHold("))
    }

    // -- the answered quiet call's end auto-resumes the parked SIP --------------

    @Test
    fun theQuietAnsweredSimCallsEndResumesTheAppParkedSipCall() {
        val collector = coordinator
            .substringAfter("cellularCallManager.snapshot.collect { snap ->")
            .substringBefore("// Strictly validate persisted line whenever SIMs or SIP accounts change.")
        // The answered quiet call is ACTIVE, so cellularCallHoldingSip arms the
        // tracker (ScreenedIncomingTest pins the predicate); its end must resume.
        assertTrue("the holding id is tracked per snapshot",
            collector.contains("val holdingSip = cellularCallHoldingSip(cell)"))
        assertTrue(
            "the auto-resume is issued for the live SIP call",
            collector.contains("setSipHold(sip.callId, false)")
        )
        val resume = collector.substringAfter("resumeSipAfterCellularEnd(").substringBefore("setSipHold(sip.callId, false)")
        assertTrue("resume gated on the holding call ending",
            resume.contains("cellularEnded = previousHoldingId != null && holdingSip == null"))
        assertTrue("resume gated on SIP being held", resume.contains("sipIsOnHold = sip.isOnHold"))
    }
}
