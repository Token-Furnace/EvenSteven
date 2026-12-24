package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #599 mute sync decision tests: Telecom-originated mute reaches the SIP engine
 * (forward), UI-originated mute pushes back into Telecom (reverse sync), and
 * Telecom echoes of our own setMuted no-op instead of toggling loops.
 *
 * Behavioural pins live on the pure [SipCallTransitions] seam; the coordinator
 * needs an Android runtime (precedent: CrossTransportCoordinatorOrderingTest),
 * so its wiring is pinned by deterministic source regressions: the push site,
 * the apply ordering and the equal-state echo guards.
 */
class SipMuteSync599Test {

    private val callId = "sip-599"

    private fun sipCall(isMuted: Boolean = false): UnifiedCallInfo = UnifiedCallInfo(
        callId = callId,
        transportType = CallTransportType.SIP,
        lineId = CallLineId.Sip("acc-599"),
        lineLabel = "Office SIP",
        remoteNumber = "+1555000599",
        remoteName = "Sip Remote",
        isIncoming = false,
        phase = CallPhase.ACTIVE,
        isMuted = isMuted
    )

    // ------------------------------------------------------- transition seam

    @Test
    fun setMute_alreadyEqual_isNoOpNull() {
        // Telecom echoing our own setMuted back with the same value must not
        // re-apply: the transition no-ops (null) instead of a copy.
        val current = sipCall(isMuted = true)
        assertNull("equal echo must no-op", SipCallTransitions.setMute(current, true))
        val unmuted = sipCall(isMuted = false)
        assertNull("equal echo must no-op", SipCallTransitions.setMute(unmuted, false))
    }

    @Test
    fun setMute_different_appliesExplicitValue() {
        val current = sipCall(isMuted = true)
        val updated = SipCallTransitions.setMute(current, false)
        assertNotNull(updated)
        assertTrue(updated!!.isMuted == false)
        assertTrue(updated.callId == callId)
    }

    @Test
    fun setMute_falseToTrue_flipsOnlyIsMuted() {
        val current = sipCall(isMuted = false)
        val updated = SipCallTransitions.setMute(current, true)
        // Unmute -> mute flip applies the explicit value (#599); whole-object
        // equality with the copy pins that phase/transportType/holds/routes
        // and the rest survive untouched.
        assertNotNull(updated)
        assertTrue(updated!!.isMuted == true)
        assertTrue(updated!! == current.copy(isMuted = true))
        assertTrue(current.isMuted == false)
    }

    @Test
    fun setMute_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.setMute(null, true))
    }

    @Test
    fun toggleMute_stillTogglesAfterEqualNoOp() {
        // The no-op guard must not freeze the toggle itself.
        val muted = sipCall(isMuted = true)
        assertNull(SipCallTransitions.setMute(muted, true))
        val toggled = SipCallTransitions.toggleMute(muted)
        assertNotNull(toggled)
        assertTrue(toggled!!.isMuted == false)
    }

    // ------------------------------------------------- coordinator source pins

    private val coordinatorSource: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val connectionSource: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt")
    ).first { it.exists() }.readText()

    private fun section(source: String, start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    @Test
    fun toggleSipMute_pushesReverseSyncAfterApply() {
        val toggle = section(
            coordinatorSource,
            "private fun toggleSipMute()",
            "private fun applySipMute"
        )
        val push = "sipConnections[info.callId]?.setMuted(next)"
        assertTrue("UI toggle must push VoipConnection.setMuted (reverse sync)", toggle.contains(push))
        val applyAt = toggle.indexOf("applySipMute(next)")
        val pushAt = toggle.indexOf(push)
        assertTrue("push site present", pushAt >= 0)
        assertTrue("apply must precede the reverse-sync push", applyAt >= 0 && applyAt < pushAt)
        assertTrue("push must carry the applied direction", toggle.contains("setMuted(next)"))
    }

    @Test
    fun applySipMute_idempotentEarlyReturnBeforePublishAndEngine() {
        val apply = section(
            coordinatorSource,
            "private fun applySipMute(muted: Boolean)",
            "fun onSipTelecomMuteUpdated"
        )
        val guard = "SipCallTransitions.setMute(info, muted) ?: return"
        assertTrue("apply must no-op on an equal/no-op transition", apply.contains(guard))
        val guardAt = apply.indexOf(guard)
        val publishAt = apply.indexOf("_sipActiveCall.value = updated")
        val engineAt = apply.indexOf("engine?.setMute(updated.isMuted)")
        assertTrue("guard present", guardAt >= 0)
        assertTrue("publish present", publishAt >= 0)
        assertTrue("engine call present", engineAt >= 0)
        assertTrue("equal no-op must return before publish", guardAt < publishAt)
        assertTrue("equal no-op must return before engine.setMute", guardAt < engineAt)
        // Publish-before-engine: coordinator state lands before the engine
        // drive so any echo/state reader observes the new mute first.
        assertTrue("publish must precede engine.setMute", publishAt < engineAt)
    }

    @Test
    fun telecomEcho_noOpsWhileAlreadyEqual() {
        val handler = section(
            coordinatorSource,
            "fun onSipTelecomMuteUpdated(callId: String, muted: Boolean)",
            "fun setSipHold"
        )
        val equalGuard = "info.isMuted == muted) return"
        assertTrue("Telecom echo with equal state must no-op", handler.contains(equalGuard))
        val guardAt = handler.indexOf(equalGuard)
        val applyAt = handler.indexOf("applySipMute(muted)")
        assertTrue("apply present", applyAt >= 0)
        assertTrue("equal echo must return before applying", guardAt >= 0 && guardAt < applyAt)
        val primaryGuard = "info.callId != callId"
        assertTrue("primary-leg guard present", handler.contains(primaryGuard))
        val primaryAt = handler.indexOf(primaryGuard)
        assertTrue("primary-leg guard precedes apply", primaryAt >= 0 && primaryAt < applyAt)
    }

    @Test
    fun voipConnection_setMuted_pushesBoundInCallServiceMuteRequest() {
        val voip = section(
            connectionSource,
            "fun setMuted(muted: Boolean)",
            "fun markDisconnected"
        )
        assertTrue(
            "VoipConnection.setMuted must push via the bound InCallService mute request",
            voip.contains("service.setMuted(muted)")
        )
        assertTrue(
            "push must be callId-guarded",
            connectionSource.contains("if (sipCallId.isNullOrBlank()) {")
        )
        assertTrue(
            "unbound push must fail loudly, never silently no-op (#1178)",
            voip.contains("Log.w(TAG, \"setMuted refused: no InCallService bound\")")
        )
    }
}
