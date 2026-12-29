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
    fun aTelecomHoldWhileTheSimCallOnlyRingsIsParkedWithoutEngineHold() {
        // #1355 shape B: the old refusal (return false, no Telecom state) caused
        // Telecom to disconnect SIP after 5s when the SIM was answered outside the
        // app. We now park: report STATE_HELD to Telecom but NEVER hold the engine
        // while the SIM only rings (#827). The real engine hold is applied only
        // once the SIM is actually answered.
        val setHold = section(coordinator, "fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {", "private fun runHoldIssue(")
        val park = setHold.substringAfter("isTelecomHoldWhileSimRinging(")
            .substringBefore("// A real (non-ringing) Telecom hold supersedes")
        assertTrue("must read the ringing SIM phase from the snapshot",
            park.contains("telecomRequested = source != null"))
        assertTrue(park.contains("hold = hold"))
        assertTrue(park.contains("cellularPhase = cellularCallManager.snapshot.value.primary?.phase"))
        // Telecom gets HELD so it can proceed to answer the SIM (fixes #1355).
        assertTrue("park must report STATE_HOLDING to Telecom", park.contains("connection?.setOnHold()"))
        assertTrue("park accepts the Telecom request at state level", park.contains("return true"))
        // But the engine must NOT be held while SIM only rings (#827 invariant).
        assertFalse("park must not run the hold issue (engine untouched)", park.contains("runHoldIssue("))
        assertFalse("park must not begin a pending engine hold", park.contains("pendingHolds.begin("))
        assertFalse("park must not schedule engine hold timeout", park.contains("scheduleHoldTimeout("))
        // The Telecom-state report happens before returning the park.
        val onHoldIdx = park.indexOf("connection?.setOnHold()")
        val returnIdx = park.lastIndexOf("return true")
        assertTrue(onHoldIdx >= 0 && returnIdx > onHoldIdx)
        // The user-park bookkeeping comes after the ringing-park branch: a parked
        // Telecom hold must not clear sipParkedByApp.
        val after = setHold.substringAfter("// A real (non-ringing) Telecom hold supersedes")
        assertTrue(after.contains("if (hold && source == null) sipParkedByApp = null"))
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
