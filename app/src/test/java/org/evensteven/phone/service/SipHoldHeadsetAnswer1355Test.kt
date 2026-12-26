package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1355 failing-first: a SIM call answered with a headset button or the call
 * key (outside the app funnel) must not end the live SIP call. Telecom's
 * sequencing answer flow requests the SIP hold BEFORE the SIM call reports
 * ACTIVE (its ANSWERED state maps to STATE_RINGING app-side and Telecom waits
 * for the hold to be confirmed before it answers), so the hold arrives while
 * the SIM call still counts as ringing; refusing it (the #827 ring-time
 * refusal) makes Telecom time out after 5 s and end the SIP call
 * ("did not reach the target state in timeout window") before it answers the
 * SIM call.
 *
 * JVM source pins (precedent SipMuteOrigin1178Test.kt): the coordinator needs
 * an Android runtime, so the funnel order is pinned deterministically.
 */
class SipHoldHeadsetAnswer1355Test {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val seam: String = listOf(
        File("src/main/java/org/evensteven/phone/service/ScreenedIncoming.kt"),
        File("app/src/main/java/org/evensteven/phone/service/ScreenedIncoming.kt")
    ).first { it.exists() }.readText()

    private fun section(source: String, start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    // -- the pure seam: Telecom's answer-in-flight hold is honored -----------

    @Test
    fun telecomHoldWhileSimRingingIsHonoredWhenTelecomAsksForTheHold() {
        assertTrue("the answer-in-flight seam exists",
            seam.contains("internal fun telecomHoldIsAnswerInFlight(telecomRequested: Boolean, hold: Boolean): Boolean"))
        val body = seam.substringAfter("internal fun telecomHoldIsAnswerInFlight(")
        assertTrue("only Telecom's own hold request is answer-in-flight",
            body.contains("telecomRequested && hold"))
    }

    // -- the funnel: the headset-answer hold reaches the hold issue -----------

    @Test
    fun aHeadsetAnswerHoldWhileTheSimCallRingsIsIssuedNotRefused() {
        val setHold = section(coordinator, "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {", "private fun runHoldIssue(")
        // The #827 ring-time refusal stays, but the answer-in-flight hold of
        // #1355 bypasses it before any Telecom-state write is skipped.
        assertTrue("refusal stays gated on the answer-in-flight seam",
            setHold.contains("isTelecomHoldWhileSimRinging("))
        assertTrue(setHold.contains("telecomHoldIsAnswerInFlight(source != null, hold)"))
        assertTrue("the bypass precedes the user-park bookkeeping",
            setHold.indexOf("telecomHoldIsAnswerInFlight(source != null, hold)") <
                setHold.indexOf("if (hold && source == null) sipParkedByApp = null"))
        // The honored hold must still begin the pending hold and issue it.
        assertTrue("the hold issue still runs", setHold.contains("pendingHolds.begin(callId, hold, baseline)"))
        assertTrue(setHold.contains("runHoldIssue(liveEngine, connection, issue)"))
    }

    @Test
    fun theHonoredHeadsetAnswerHoldArmsTheRollbackGuard() {
        val setHold = section(coordinator, "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {", "private fun runHoldIssue(")
        val arm = setHold.substringAfter("pendingHolds.begin(callId, hold, baseline)")
        assertTrue("the rollback arms only for the Telecom-requested hold",
            arm.contains("telecomHoldWhileSimRinging && hold"))
        assertTrue("the app's own park skips the rollback", arm.contains("sipParkedByApp != callId"))
        assertTrue(arm.contains("armTelecomHoldRollback(callId, ringingCellIdOf(snap))"))
    }

    // -- the rollback keeps #827: no answer means the SIP call comes back ---

    @Test
    fun theRollbackResumesTheHonoredSipCallWhenTheSimCallNeverAnswers() {
        val rollback = section(coordinator, "private fun rollbackTelecomHonoredHold(", "\n    private fun ")
        assertTrue("an answered SIM call clears the arm without resuming",
            rollback.contains("it.second == CallPhase.ACTIVE || it.second == CallPhase.ON_HOLD"))
        assertTrue("the honored SIP call resumes only while still held",
            rollback.contains("if (!sip.isOnHold) return"))
        assertTrue(rollback.contains("setSipHold(sipCallId, false)"))
    }

    @Test
    fun aRingingSimCallThatEndsUnansweredRollsBackAtOnce() {
        val tick = section(coordinator, "private fun telecomHoldRollbackTick(", "\n    private fun ")
        assertTrue("ended unanswered legs roll back", tick.contains("tracked?.second == CallPhase.ENDED || tracked?.second == CallPhase.DISCONNECTING"))
        assertTrue(tick.contains("rollbackTelecomHonoredHold(armed)"))
    }
}
