package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #827 GAP 3 - target file: app/src/test/java/org/evensteven/phone/service/
 * SipConnectionActiveWhileSimRingsWiringTest.kt (new; beside SipMuteOrigin1178Test.kt).
 *
 * The acceptance audit gap: no test that the SIP Telecom connection reports
 * STATE_ACTIVE while a SIM call rings beside it ("one active + one waiting"
 * Bluetooth headset view). Telecom's headset call list follows the connection
 * states we publish (VoipConnection.setOnHold/setActive), so the regression to
 * pin is: while the SIM call only rings, nothing may move the live SIP connection
 * to HOLDING - in particular a Telecom-requested hold (Connection.onHold) must be
 * refused before any Telecom-state write.
 *
 * Existing coverage: isTelecomHoldWhileSimRinging is predicate-tested in
 * app/src/test/java/org/evensteven/phone/service/ScreenedIncomingTest.kt
 * (telecomHoldWhileSimRinging_isRefused...), the refusal call site order is pinned in
 * IncomingRingWiringTest.sipIsParkedOnlyWhenTheSimCallIsAnswered. The funnels
 * VoipConnection.onHold -> setSipHold(it, true, this@VoipConnection) and the ACTIVE
 * writers have no test of their own (grep: only production hits).
 *
 * JVM source pins (precedent SipMuteOrigin1178Test: "the coordinator needs an
 * Android runtime, so ... pinned deterministically"); VoipConnection cannot be
 * constructed on the host (android.telecom.Connection stub).
 */
class SipConnectionActiveWhileSimRingsWiringTest {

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

    // -- Telecom's hold request funnels into the coordinator ------------------

    @Test
    fun telecomHoldAndUnholdFunnelIntoSetSipHoldWithTheConnectionAsSource() {
        val onHold = section(connection, "override fun onHold()", "override fun onPlayDtmfTone(")
        assertTrue("Telecom hold must ask the coordinator, marked telecom-requested",
            onHold.contains("setSipHold(it, true, this@VoipConnection)"))
        assertTrue("Telecom unhold must ask the coordinator, marked telecom-requested",
            onHold.contains("setSipHold(it, false, this@VoipConnection)"))
    }

    // -- the refusal leaves the connection exactly as it was -------------------

    @Test
    fun aTelecomHoldWhileTheSimCallOnlyRingsIsRefusedBeforeAnyTelecomStateWrite() {
        val setHold = section(coordinator, "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {", "private fun runHoldIssue(")
        val refusal = setHold.substringAfter("isTelecomHoldWhileSimRinging(").substringBefore("// #844: a hold that Telecom did not ask for")
        assertTrue("refusal must read the ringing SIM phase from the snapshot",
            refusal.contains("telecomRequested = source != null"))
        assertTrue(refusal.contains("hold = hold"))
        assertTrue(refusal.contains("cellularPhase = cellularCallManager.snapshot.value.primary?.phase"))
        assertTrue("refused hold returns false", refusal.contains("return false"))
        assertFalse("refusal must not publish a Telecom state change", refusal.contains("setOnHold()"))
        assertFalse("refusal must not publish a Telecom state change", refusal.contains("setActive()"))
        assertFalse("refusal must not run the hold issue", refusal.contains("runHoldIssue("))
        assertFalse("refusal must not begin a pending hold", refusal.contains("pendingHolds.begin("))
        // The user-park bookkeeping comes after the refusal: a refused Telecom
        // hold must not clear sipParkedByApp.
        val after = setHold.substringAfter("isTelecomHoldWhileSimRinging(")
        assertTrue(after.indexOf("return false") < after.indexOf("if (hold && source == null) sipParkedByApp = null"))
    }

    // -- the only hold writer is a confirmed publish ---------------------------

    @Test
    fun theConnectionFollowsOnlyAConfirmedHoldPublish() {
        val publish = section(coordinator, "private fun publishConfirmedLocalHold(", "private fun sipCallById(")
        assertTrue("publish gates on the snapshot transition", publish.contains("if (!published) return"))
        assertTrue(
            "hold writer must sit after the gate",
            publish.indexOf("connection?.setOnHold()") > publish.indexOf("if (!published) return")
        )
        assertTrue(
            "resume writer must sit after the gate",
            publish.indexOf("connection?.setActive()") > publish.indexOf("if (!published) return")
        )
    }

    // -- the ACTIVE writers that keep the headset view honest ------------------

    @Test
    fun theSipConnectionIsReportedActiveAtAnswerAndConnect() {
        val answer = section(coordinator, "fun answerSipCall(callId: String, withVideo: Boolean = false) {", "fun setSipVideoWindows(")
        assertTrue("answer reports ACTIVE before the engine dispatch",
            answer.indexOf("sipConnections[callId]?.setActive()") < answer.indexOf("engine?.answer(callId, withVideo = canVideo)"))
        val connected = section(coordinator, "override fun onCallConnected(", "if (isSecondary) {")
        assertTrue("connect reports ACTIVE only for a call that was not held already",
            connected.contains("info.connectedAtMs <= 0L && !updated.isOnHold && !updated.holdPending"))
        assertTrue(connected.contains("sipConnections[callKey]?.setActive()"))
    }
}
