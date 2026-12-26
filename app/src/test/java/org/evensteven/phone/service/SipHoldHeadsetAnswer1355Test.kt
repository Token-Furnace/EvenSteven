package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1355 shape B - failing-first: replaces Steve's honor+rollback pins that
 * assumed the telecomHoldIsAnswerInFlight seam. On the OLD mechanism these pins
 * fail (the hold was honored then rolled back after the 1500 ms grace window,
 * silencing SIP for the grace window = #827 violation); on the DELTA they pass
 * (park: STATE_HELD to Telecom immediately, engine NEVER held while the SIM
 * only rings, real engine hold applied only on SIM answer, park cleared when
 * the SIM ends unanswered, no grace silence, no hold/resume cycle).
 *
 * JVM source pins (precedent SipMuteOrigin1178Test.kt): the coordinator needs
 * an Android runtime, so the funnel order is pinned deterministically from
 * source.
 */
class SipHoldHeadsetAnswer1355Test {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun section(source: String, start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    // -- the refusal predicate is kept at all times -------------------------

    @Test
    fun telecomHoldWhileSimRingingPredicateIsConsultedAtAllTimes() {
        val setHold = section(coordinator, "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {", "private fun runHoldIssue(")
        assertTrue("setSipHold consults isTelecomHoldWhileSimRinging",
            setHold.contains("isTelecomHoldWhileSimRinging("))
        assertTrue("reads telecomRequested = source != null",
            setHold.contains("telecomRequested = source != null"))
        assertTrue("reads hold = hold",
            setHold.contains("hold = hold"))
        assertTrue("reads the ringing SIM phase from the snapshot",
            setHold.contains("cellularPhase = cellularCallManager.snapshot.value.primary?.phase"))
    }

    // -- Telecom hold while SIM ringing is PARKED (STATE_HELD), not refused --

    @Test
    fun telecomHoldWhileSimRingingIsParkedNotRefused() {
        val setHold = section(coordinator, "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {", "private fun runHoldIssue(")
        val park = setHold.substringAfter("isTelecomHoldWhileSimRinging(")
            .substringBefore("// A real (non-ringing) Telecom hold supersedes")
        // Reports STATE_HELD to Telecom so it can proceed to answer the SIM.
        assertTrue("park reports STATE_HOLDING to Telecom", park.contains("connection?.setOnHold()"))
        assertTrue("park accepts the Telecom request at state level", park.contains("return true"))
        assertTrue("park records the parked hold", park.contains("parkedTelecomHold = ParkedTelecomHold("))
        assertTrue("park captures the ringing SIM id", park.contains("ringingSimCallId ="))
        assertTrue("park schedules the watchdog", park.contains("scheduleParkedTelecomHoldTimeout(callId, token)"))
        // Engine must NOT be held while SIM only rings (#827 invariant).
        assertFalse("park must not run the hold issue (engine untouched)", park.contains("runHoldIssue("))
        assertFalse("park must not begin a pending engine hold", park.contains("pendingHolds.begin("))
        assertFalse("park must not schedule engine hold timeout", park.contains("scheduleHoldTimeout("))
        // Order: setOnHold before return true.
        val onHoldIdx = park.indexOf("connection?.setOnHold()")
        val returnIdx = park.lastIndexOf("return true")
        assertTrue(onHoldIdx >= 0 && returnIdx > onHoldIdx)
    }

    // -- real engine hold applied only on SIM answer transition -------------

    @Test
    fun simAnswerAppliesParkedHoldAsRealEngineHoldOnce() {
        val pause = section(coordinator, "private fun pauseActiveSipCallIfAny() {", "// #831: the second half of leaving Bluetooth;")
        // Park-apply is consulted before the normal pause path.
        assertTrue("pause consults hasParkedTelecomHold", pause.contains("hasParkedTelecomHold(sip.callId)"))
        assertTrue("pause calls applyParkedTelecomHoldIfAnswered", pause.contains("applyParkedTelecomHoldIfAnswered(sip.callId)"))
        val applyIdx = pause.indexOf("applyParkedTelecomHoldIfAnswered(sip.callId)")
        val normalHoldIdx = pause.indexOf("if (setSipHold(sip.callId, true) && !userIsParkingIt) sipParkedByApp = sip.callId")
        assertTrue("park apply handled before normal app-park hold", applyIdx in 0 until normalHoldIdx)

        val apply = section(coordinator, "private fun applyParkedTelecomHoldIfAnswered(sipCallId: String) {", "private fun resumeParkedTelecomHoldIfUnanswered(")
        assertTrue("apply is scoped to the parked call", apply.contains("if (parked.sipCallId != sipCallId) return"))
        assertTrue("apply only after SIM no longer ringing",
            apply.contains("cellPhase == CallPhase.INCOMING || cellPhase == CallPhase.RINGING"))
        assertTrue("apply clears park before engine hold", apply.contains("parkedTelecomHold = null"))
        assertTrue("clear precedes engine hold issue",
            apply.indexOf("parkedTelecomHold = null") < apply.indexOf("setSipHold(sipCallId, true, source = connection)"))
        assertTrue("real engine hold uses Telecom connection as source",
            apply.contains("setSipHold(sipCallId, true, source = connection)"))
        assertTrue("failure keeps Telecom consistent", apply.contains("connection.setActive()"))
    }

    // -- SIM ends unanswered: park cleared, Telecom resumed, no engine hold --

    @Test
    fun unansweredRingingSimEndClearsParkAndResumesTelecomOnly() {
        val collector = coordinator
            .substringAfter("cellularCallManager.snapshot.collect { snap ->")
            .substringBefore("// Strictly validate persisted line whenever SIMs or SIP accounts change.")
        assertTrue("collector clears parked hold when parked SIM is gone unanswered",
            collector.contains("resumeParkedTelecomHoldIfUnanswered(previousId)"))
        assertTrue(collector.contains("parkedSimGone"))

        val resume = section(coordinator, "private fun resumeParkedTelecomHoldIfUnanswered(ringingSimCallId: String?) {", "private fun rebuildSipCallInfo(")
        assertTrue(resume.contains("parkedTelecomHold = null"))
        assertTrue("Telecom-side resume only", resume.contains("connection?.setActive()"))
        assertFalse("must not issue engine resume", resume.contains("setSipHold("))
        assertFalse("must not arm app-park marker", resume.contains("sipParkedByApp"))
    }

    // -- watchdog re-arms while SIM still rings; already-parked re-schedules --

    @Test
    fun parkedHoldWatchdogReArmsWhileSimStillRinging() {
        val watchdog = section(coordinator, "private fun scheduleParkedTelecomHoldTimeout(callId: String, token: Long) {", "private fun applyParkedTelecomHoldIfAnswered(")
        assertTrue(watchdog.contains("delay(PARKED_TELECOM_HOLD_TIMEOUT_MS)"))
        assertTrue(watchdog.contains("if (parked.token != token || parked.sipCallId != callId) return@launch"))
        assertTrue(watchdog.contains("parkedTelecomHold = null"))
        assertTrue(watchdog.contains("sipConnections[callId]?.setActive()"))
        assertFalse("watchdog must not touch engine", watchdog.contains("setSipHold("))
        // Re-arm loop: continues while still ringing instead of clearing at 30 s;
        // the overall bound pins the park age so it cannot be re-armed forever.
        assertTrue("watchdog re-arms while SIM still ringing", watchdog.contains("if (parkedRinging)"))
        assertTrue("watchdog overall bound pins park age", watchdog.contains("PARKED_TELECOM_HOLD_MAX_MS"))
        assertTrue("watchdog starts bound at park creation", watchdog.contains("parkedTelecomHoldStartedAtMs"))
        assertTrue("watchdog cancels previous watchdog on re-schedule",
            watchdog.contains("parkedTelecomHoldWatchdogJob?.cancel()"))
    }

    @Test
    fun telecomUnholdWhileParkedClearsParkWithoutEngineResume() {
        val setHold = section(coordinator, "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {", "private fun runHoldIssue(")
        val unholdPark = setHold.substringAfter("Telecom unholding a leg we only parked")
            .substringBefore("// #844: a hold that Telecom did not ask for")
        assertTrue(unholdPark.contains("if (!hold && source != null)"))
        assertTrue(unholdPark.contains("clearParkedTelecomHold(callId)"))
        assertTrue(unholdPark.contains("connection?.setActive()"))
        assertTrue(unholdPark.contains("return true"))
        assertFalse("parked unhold must not issue engine resume", unholdPark.contains("runHoldIssue("))
        assertFalse("parked unhold must not begin engine pending", unholdPark.contains("pendingHolds.begin("))
    }

    // -- the honor seam and rollback guard are gone -------------------------

    @Test
    fun honorSeamAndRollbackGuardAreRemoved() {
        assertFalse("telecomHoldIsAnswerInFlight seam removed",
            coordinator.contains("telecomHoldIsAnswerInFlight"))
        assertFalse("armTelecomHoldRollback removed",
            coordinator.contains("armTelecomHoldRollback"))
        assertFalse("rollbackTelecomHonoredHold removed",
            coordinator.contains("rollbackTelecomHonoredHold"))
        assertFalse("telecomHoldRollbackTick removed",
            coordinator.contains("telecomHoldRollbackTick"))
        assertFalse("TELECOM_HOLD_ROLLBACK_GRACE_MS removed",
            coordinator.contains("TELECOM_HOLD_ROLLBACK_GRACE_MS"))
    }
}
