package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1355 - target file: app/src/test/java/org/evensteven/phone/service/
 * TelecomHoldWhileSimRingingParkWiringTest.kt (new).
 *
 * Bug: Telecom onHold() arrives while a SIM call is only RINGING (outside-app
 * answer path). The old refusal returned false and never reported STATE_HELD, so
 * Telecom disconnected SIP after ~5s and then answered the SIM. The engine must
 * still NOT be held while the SIM only rings (#827 audio).
 *
 * Shape B (park): report STATE_HOLDING to Telecom immediately, keep the engine
 * running, apply the real engine hold only once the SIM is actually answered, and
 * clear/resume Telecom if the SIM ends unanswered. No #827 predicate change.
 *
 * E1 repair (checker): the section end marker for resumeParkedTelecomHoldIfUnanswered
 * is `private fun rebuildSipCallInfo(` (answerCurrentOrById is declared before it).
 * E2 repair (checker): sipCallEndDropsParkedHold's section must extend to
 * `val secondary = _sipSecondaryLeg.value` so crossTransportHolds.onSipCallEnded
 * is inside the compared section.
 * E3 repair (checker): scheduleParkedTelecomHoldTimeout re-arms while the same
 * SIM call still legitimately INCOMING/RINGING (if (stillRinging) continue) and
 * the already-parked branch re-schedules the watchdog.
 *
 * JVM source pins (precedent SipConnectionActiveWhileSimRingsWiringTest /
 * QuietSimAnswerParkResumeWiringTest): coordinator needs an Android runtime.
 */
class TelecomHoldWhileSimRingingParkWiringTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val connection: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt")
    ).first { it.exists() }.readText()

    private val seam: String = listOf(
        File("src/main/java/org/evensteven/phone/service/ScreenedIncoming.kt"),
        File("app/src/main/java/org/evensteven/phone/service/ScreenedIncoming.kt")
    ).first { it.exists() }.readText()

    private fun section(source: String, start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    // (a) Telecom hold while SIM ringing -> park reported (STATE_HOLDING via
    // setOnHold path) WITHOUT engine hold.

    @Test
    fun telecomHoldWhileSimRingingParksTelecomStateWithoutEngineHold() {
        val setHold = section(
            coordinator,
            "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {",
            "private fun runHoldIssue("
        )
        val park = setHold.substringAfter("isTelecomHoldWhileSimRinging(")
            .substringBefore("// A real (non-ringing) Telecom hold supersedes")

        // Reports HOLDING to Telecom so it can proceed to answer the SIM.
        assertTrue("park must report STATE_HOLDING to Telecom", park.contains("connection?.setOnHold()"))
        assertTrue("park must return true (Telecom request accepted at state level)", park.contains("return true"))
        assertTrue("park records the parked hold", park.contains("parkedTelecomHold = ParkedTelecomHold("))
        assertTrue("park captures the ringing SIM id", park.contains("ringingSimCallId ="))

        // Engine must NOT be held while SIM only rings (#827).
        assertFalse("park must not issue an engine hold", park.contains("runHoldIssue("))
        assertFalse("park must not begin a pending engine hold", park.contains("pendingHolds.begin("))
        assertFalse("park must not schedule engine hold timeout", park.contains("scheduleHoldTimeout("))

        // The Telecom-state report happens before returning the park.
        val onHoldIdx = park.indexOf("connection?.setOnHold()")
        val returnIdx = park.lastIndexOf("return true")
        assertTrue(onHoldIdx >= 0 && returnIdx > onHoldIdx)

        // Watchdog bound is scheduled so the park cannot stick forever.
        assertTrue("park schedules a watchdog", park.contains("scheduleParkedTelecomHoldTimeout(callId, token)"))
    }

    @Test
    fun telecomHoldUnholdStillFunnelThroughVoipConnectionSource() {
        val onHold = section(connection, "override fun onHold()", "override fun onPlayDtmfTone(")
        assertTrue(onHold.contains("setSipHold(it, true, this@VoipConnection)"))
        assertTrue(onHold.contains("setSipHold(it, false, this@VoipConnection)"))
    }

    // (b) SIM answered -> engine hold applied exactly once.

    @Test
    fun parkedHoldAppliedAsRealEngineHoldOnceSimAnswered() {
        val apply = section(
            coordinator,
            "private fun applyParkedTelecomHoldIfAnswered(sipCallId: String) {",
            "private fun resumeParkedTelecomHoldIfUnanswered("
        )
        // Idempotent / scoped to the parked call.
        assertTrue(apply.contains("val parked = parkedTelecomHold ?: return"))
        assertTrue(apply.contains("if (parked.sipCallId != sipCallId) return"))
        // Only after SIM is no longer ringing.
        assertTrue(apply.contains("cellPhase == CallPhase.INCOMING || cellPhase == CallPhase.RINGING"))
        // Clears park before applying so it cannot double-apply.
        assertTrue(apply.contains("parkedTelecomHold = null"))
        assertTrue(
            "clear happens before engine hold issue",
            apply.indexOf("parkedTelecomHold = null") < apply.indexOf("setSipHold(sipCallId, true, source = connection)")
        )
        // Real engine hold uses the Telecom connection as source (predicate false
        // because SIM is no longer ringing) and avoids #844 sipParkedByApp=null.
        assertTrue(apply.contains("setSipHold(sipCallId, true, source = connection)"))
        // Failure keeps Telecom consistent.
        assertTrue(apply.contains("connection.setActive()"))
    }

    @Test
    fun simAnswerTransitionAppliesParkedHoldAndRemainsIdempotent() {
        val pause = section(coordinator, "private fun pauseActiveSipCallIfAny() {", "// #831: the second half of leaving Bluetooth;")
        // Park-apply is consulted before the normal pause path.
        assertTrue(pause.contains("hasParkedTelecomHold(sip.callId)"))
        assertTrue(pause.contains("applyParkedTelecomHoldIfAnswered(sip.callId)"))
        val applyIdx = pause.indexOf("applyParkedTelecomHoldIfAnswered(sip.callId)")
        val normalHoldIdx = pause.indexOf("if (setSipHold(sip.callId, true) && !userIsParkingIt) sipParkedByApp = sip.callId")
        assertTrue("park apply is handled before normal app-park hold", applyIdx in 0 until normalHoldIdx)

        // Snapshot answer transition still routes through pauseActiveSipCallIfAny.
        val transition = section(
            coordinator,
            "val cellularAnswered = cell != null && cell.callId == previousId &&",
            "lastCellularPhase = cell?.phase"
        )
        assertTrue(transition.contains("isCellularAnswerTransition(lastCellularPhase, cell.phase)"))
        assertTrue(transition.contains("pauseActiveSipCallIfAny()"))
    }

    // (c) SIM ends unanswered -> park cleared, SIP never engine-held, auto-resume not armed.

    @Test
    fun unansweredRingingSimEndClearsParkAndResumesTelecomOnly() {
        val collector = coordinator
            .substringAfter("cellularCallManager.snapshot.collect { snap ->")
            .substringBefore("// Strictly validate persisted line whenever SIMs or SIP accounts change.")
        assertTrue("collector clears parked hold when parked SIM is gone unanswered",
            collector.contains("resumeParkedTelecomHoldIfUnanswered(previousId)"))
        assertTrue(collector.contains("parkedSimGone"))

        val resume = section(
            coordinator,
            "private fun resumeParkedTelecomHoldIfUnanswered(ringingSimCallId: String?) {",
            "private fun rebuildSipCallInfo("
        )
        assertTrue(resume.contains("parkedTelecomHold = null"))
        assertTrue("Telecom-side resume only", resume.contains("connection?.setActive()"))
        assertFalse("must not issue engine resume", resume.contains("setSipHold("))
        assertFalse("must not arm app-park marker", resume.contains("sipParkedByApp"))
    }

    @Test
    fun parkedHoldWatchdogResumesTelecomOnly() {
        val watchdog = section(
            coordinator,
            "private fun scheduleParkedTelecomHoldTimeout(callId: String, token: Long) {",
            "private fun applyParkedTelecomHoldIfAnswered("
        )
        assertTrue(watchdog.contains("delay(PARKED_TELECOM_HOLD_TIMEOUT_MS)"))
        assertTrue(watchdog.contains("if (parked.token != token || parked.sipCallId != callId) return@launch"))
        assertTrue(watchdog.contains("parkedTelecomHold = null"))
        assertTrue(watchdog.contains("sipConnections[callId]?.setActive()"))
        assertFalse("watchdog must not touch engine", watchdog.contains("setSipHold("))
    }

    // (d) onUnhold while parked -> cleared.

    @Test
    fun telecomUnholdWhileParkedClearsParkWithoutEngineResume() {
        val setHold = section(
            coordinator,
            "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {",
            "private fun runHoldIssue("
        )
        val unholdPark = setHold.substringAfter("Telecom unholding a leg we only parked")
            .substringBefore("// #844: a hold that Telecom did not ask for")
        assertTrue(unholdPark.contains("if (!hold && source != null)"))
        assertTrue(unholdPark.contains("hasParkedTelecomHold") || unholdPark.contains("parkedTelecomHold"))
        assertTrue(unholdPark.contains("clearParkedTelecomHold(callId)"))
        assertTrue(unholdPark.contains("connection?.setActive()"))
        assertTrue(unholdPark.contains("return true"))
        // Must not reach the engine resume path.
        assertFalse("parked unhold must not issue engine resume", unholdPark.contains("runHoldIssue("))
        assertFalse("parked unhold must not begin engine pending", unholdPark.contains("pendingHolds.begin("))
    }

    @Test
    fun sipCallEndDropsParkedHold() {
        val clear = section(coordinator, "private fun clearSipActiveCall(callKey: String) {", "val secondary = _sipSecondaryLeg.value")
        assertTrue("ending SIP leg must drop a parked Telecom hold", clear.contains("clearParkedTelecomHold(callKey)"))
        assertTrue(
            "park drop happens before cross-transport cleanup",
            clear.indexOf("clearParkedTelecomHold(callKey)") < clear.indexOf("crossTransportHolds.onSipCallEnded(callKey)")
        )
    }

    // (e) watchdog re-arm matches the parked SIM call id, not any ringing primary.

    @Test
    fun parkedWatchdogRearmMatchesTheParkedSimCallId() {
        val watchdog = section(
            coordinator,
            "private fun scheduleParkedTelecomHoldTimeout(callId: String, token: Long) {",
            "private fun applyParkedTelecomHoldIfAnswered("
        )
        assertTrue("re-arm only while the parked SIM itself still rings",
            watchdog.contains("cell.callId == parked.ringingSimCallId"))
        assertTrue(watchdog.contains("if (parkedRinging)"))
        assertTrue("overall bound checks the park age since mint",
            watchdog.contains("PARKED_TELECOM_HOLD_MAX_MS"))
    }

    // (f) F10 (465 note ii): a secondary SIM answered while the primary still
    // rings does not clear/apply the primary park; the lie persists until the
    // primary ends or the watchdog overall bound fires. ACCEPTABLE-KNOWN gap,
    // pinned here so a future secondary-leg fix updates it deliberately.

    @Test
    fun secondaryAnswerWhilePrimaryRingsDoesNotClearPark() {
        val watchdog = section(
            coordinator,
            "private fun scheduleParkedTelecomHoldTimeout(callId: String, token: Long) {",
            "private fun applyParkedTelecomHoldIfAnswered("
        )
        assertTrue("watchdog tracks the primary leg only",
            watchdog.contains("val cell = cellularCallManager.snapshot.value.primary"))
        val apply = section(
            coordinator,
            "private fun applyParkedTelecomHoldIfAnswered(sipCallId: String) {",
            "private fun resumeParkedTelecomHoldIfUnanswered("
        )
        assertTrue("apply tracks the primary leg only",
            apply.contains("val cell = cellularCallManager.snapshot.value.primary"))
        assertTrue("apply refuses while the primary still rings",
            apply.contains("if (cellPhase == CallPhase.INCOMING || cellPhase == CallPhase.RINGING) return"))
        val transition = section(
            coordinator,
            "val cellularAnswered = cell != null && cell.callId == previousId &&",
            "lastCellularPhase = cell?.phase"
        )
        assertTrue(transition.contains("isCellularAnswerTransition(lastCellularPhase, cell.phase)"))
        assertTrue(transition.contains("pauseActiveSipCallIfAny()"))
    }

    // (g) F6 (465 note ii): an emergency dial (DIALING->ACTIVE) is not an
    // answer transition, and a fresh Telecom hold supersedes a stale park.
    // ACCEPTABLE-KNOWN pre-existing gap, pinned so resolution is deliberate.

    @Test
    fun emergencyTransitionIsNotAnAnswerTransitionAndNewTelecomHoldClearsPark() {
        val setHold = section(
            coordinator,
            "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {",
            "private fun runHoldIssue("
        )
        val supersede = setHold.substringAfter("// A real (non-ringing) Telecom hold supersedes")
        assertTrue("a real Telecom hold clears any stale park for the leg",
            supersede.contains("if (hold && source != null) clearParkedTelecomHold(callId)"))
        val transitionBody = seam
            .substringAfter("internal fun isCellularAnswerTransition(")
            .substringBefore("internal fun isTelecomHoldWhileSimRinging(")
        assertTrue("answer transition is ringing->ACTIVE only",
            transitionBody.contains("previousPhase == CallPhase.INCOMING || previousPhase == CallPhase.RINGING"))
        assertFalse("emergency DIALING->ACTIVE is not an answer transition",
            transitionBody.contains("DIALING"))
    }

    // (h) REPAIR ordering (PR #1406): the parked-SIM-gone check must read the
    // PREVIOUS cellular phase, captured alongside previousId BEFORE
    // `lastCellularPhase = cell?.phase` overwrites it with the current phase.
    // Otherwise a ringing SIM that ends unanswered (cell null / ENDED / IDLE)
    // leaves lastCellularPhase holding the CURRENT phase, parkedSimGone goes
    // false and the park survives until the watchdog wake (up to 30s) instead
    // of clearing immediately.

    @Test
    fun unansweredSimEndClearsParkImmediatelyUsingPreviousPhase() {
        val collector = coordinator
            .substringAfter("cellularCallManager.snapshot.collect { snap ->")
            .substringBefore("// Strictly validate persisted line whenever SIMs or SIP accounts change.")
        // The previous phase is captured with previousId, before the assignment.
        val prevIdIdx = collector.indexOf("val previousId = lastCellularPrimaryId")
        val captureIdx = collector.indexOf("val previousPhase = lastCellularPhase")
        val assignIdx = collector.indexOf("lastCellularPhase = cell?.phase")
        assertTrue("previous phase captured alongside the previousId capture",
            captureIdx > prevIdIdx)
        assertTrue("previous phase captured before the current-phase assignment",
            captureIdx in 0 until assignIdx)
        // parkedSimGone reads the captured previous phase, not the current one.
        val gone = collector.substringAfter("val parkedSimGone = parked != null &&")
        assertTrue("parkedSimGone tests the previous ringing phase",
            gone.contains("previousPhase == CallPhase.INCOMING || previousPhase == CallPhase.RINGING"))
        assertFalse("parkedSimGone must not read the current-phase variable",
            gone.contains("lastCellularPhase == CallPhase.INCOMING"))
        // The previous-phase read stays after the assignment line but reads the
        // pre-assignment capture, so no block moved and semantics are immediate.
        val goneIdx = collector.indexOf("previousPhase == CallPhase.INCOMING || previousPhase == CallPhase.RINGING")
        assertTrue("parkedSimGone previous-phase read sits after the assignment line",
            goneIdx > assignIdx)
        assertTrue("immediate clear still wired to the unanswered SIM leg",
            gone.contains("resumeParkedTelecomHoldIfUnanswered(previousId)"))
    }
}
