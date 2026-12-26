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
}
