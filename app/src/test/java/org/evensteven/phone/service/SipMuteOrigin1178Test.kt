package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1178 artefact-gate tests: Telecom re-delivers its mute state to the
 * connection callbacks on call-state changes (hold/resume, second-call
 * creation, route change) without any service-wide muted true->false
 * transition. Such a re-delivered false is an artefact and must never
 * forward-unmute an in-app-muted call — even while the connection's Telecom
 * ack ([VoipConnection.telecomAckedMuted]) still reads true, and even when
 * Telecom never acked our mute=true at all. A Telecom false reaches the
 * forward seam only while Telecom itself transitioned service-wide muted
 * true -> false off the bound InCallService (genuine Telecom-origin unmute:
 * headset/system unmute, #599).
 *
 * Behavioural pins live on source regressions (same precedent as
 * SipMuteAck1178Test / SipMuteSync599Test): the coordinator needs an Android
 * runtime, so the gate wiring, the origin-flag set/clear sites and the
 * consume-before-apply order are pinned deterministically.
 */
class SipMuteOrigin1178Test {

    private val coordinatorSource: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val cellularSource: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private val incallSource: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/EvenStevenInCallService.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/EvenStevenInCallService.kt")
    ).first { it.exists() }.readText()

    private val connectionSource: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt")
    ).first { it.exists() }.readText()

    private fun section(source: String, start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    private val handler: String
        get() = section(
            coordinatorSource,
            "fun onSipTelecomMuteUpdated(callId: String, muted: Boolean)",
            "fun setSipHold"
        )

    // ------------------------------------------------- artefact gate on the forward

    @Test
    fun artefactTelecomFalse_appliesOnlyViaWindowVerdict() {
        // #599: the false direction now goes through the window verdict
        // (genuine+acked, or artefact-window passed with ack/Telecom
        // origin); the decision still precedes applySipMute.
        assertTrue(
            "false forward must go through the window verdict",
            handler.contains("SipCallTransitions.shouldApplyTelecomUnmute(")
        )
        val applyAt = handler.indexOf("applySipMute(muted)")
        val gateAt = handler.indexOf("val apply = if (muted)")
        assertTrue("gate present", gateAt >= 0)
        assertTrue("gate must decide BEFORE applySipMute", gateAt < applyAt)
    }

    @Test
    fun genuineOrigin_consumedPerPrimaryDeliveryBeforeEqualGuard() {
        // Every primary-leg delivery consumes the marker (equal echoes too) so
        // it can never bless a later artefact re-delivery.
        val consumeAt = handler.indexOf("val genuineUnmute = telecomServiceUnmuted")
        assertTrue("consume site present", consumeAt >= 0)
        assertTrue("marker reset on consume", handler.contains("telecomServiceUnmuted = false"))
        val equalAt = handler.indexOf("info.isMuted == muted) return")
        assertTrue("equal guard present", equalAt >= 0)
        assertTrue("consume must precede the equal-guard return", consumeAt < equalAt)
    }

    @Test
    fun secondaryLeg_doesNotConsumeOriginMarker() {
        // Secondary-leg deliveries return before the consume so the primary
        // leg's own connection delivery still sees the genuine transition.
        val primaryAt = handler.indexOf("if (info.callId != callId) return")
        val consumeAt = handler.indexOf("val genuineUnmute = telecomServiceUnmuted")
        assertTrue("primary-leg guard present", primaryAt >= 0)
        assertTrue("consume present", consumeAt >= 0)
        assertTrue("primary guard must precede consume", primaryAt < consumeAt)
    }

    @Test
    fun suppressedArtefact_stillRepushesMuteBounded() {
        val repushAt = handler.indexOf("connection?.setMuted(true)")
        val applyAt = handler.indexOf("applySipMute(muted)")
        assertTrue("repush present", repushAt >= 0)
        assertTrue("apply present", applyAt >= 0)
        assertTrue("suppress branch must return before applying", repushAt < applyAt)
    }

    // ------------------------------------------------- origin marker set sites

    @Test
    fun serviceWideTrueFalseTransition_setsOriginMarker() {
        val muteCb = section(
            cellularSource,
            "fun onMuteStateChanged(service: InCallService, muted: Boolean)",
            "fun onAudioStateChanged"
        )
        assertTrue(
            "true echo still feeds the ack registry",
            muteCb.contains("onInCallServiceMuteEcho()")
        )
        assertTrue(
            "false echo with a true->false transition must set the origin marker",
            muteCb.contains("onInCallServiceUnmuteEcho()")
        )
        val audio = section(
            cellularSource,
            "fun onAudioStateChanged(service: InCallService, audioState: CallAudioState)",
            "fun onCallRemoved"
        )
        assertTrue(
            "deprecated snapshot flip must set the origin marker",
            audio.contains("onInCallServiceUnmuteEcho()")
        )
        assertTrue(
            "marker set only on a real true->false flip (route-only stays silent)",
            audio.contains("prevMuted && !audioState.isMuted")
        )
    }

    @Test
    fun staleOriginMarker_clearedAtArtefactWindows() {
        // hold/resume entry clears before Telecom reports the new call state
        assertTrue(
            coordinatorSource.contains("fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {")
        )
        val hold = section(
            coordinatorSource,
            "fun setSipHold(callId: String, hold: Boolean",
            "val operation = if (hold) \"hold\" else \"resume\""
        )
        assertTrue("hold/resume entry clears the marker", hold.contains("telecomServiceUnmuted = false"))
        // dial (second-call creation) clears before the INVITE goes out
        val dial = section(
            coordinatorSource,
            "asSecondaryLeg: Boolean = false",
            "leaveQuietSipCallToDial()"
        )
        assertTrue("dial entry clears the marker", dial.contains("telecomServiceUnmuted = false"))
        // second incoming call creation clears
        val incoming = section(
            coordinatorSource,
            "fun acceptIncomingConnection(callId: String, conn: VoipConnection): Boolean {",
            "val current = _sipActiveCall.value"
        )
        assertTrue("incoming creation clears the marker", incoming.contains("telecomServiceUnmuted = false"))
    }

    @Test
    fun appToggleAndTrueEcho_clearStaleMarker() {
        val toggle = section(
            coordinatorSource,
            "private fun toggleSipMute()",
            "val next = !info.isMuted"
        )
        assertTrue("app toggle clears the marker", toggle.contains("telecomServiceUnmuted = false"))
        val echo = section(
            coordinatorSource,
            "fun onInCallServiceMuteEcho()",
            "sipConnections[id]?.recordTelecomMutedAck()"
        )
        assertTrue("true echo clears the marker before acking", echo.contains("telecomServiceUnmuted = false"))
    }

    @Test
    fun callEnd_clearsStaleMarker() {
        val end = section(
            coordinatorSource,
            "private fun clearSipActiveCall(callKey: String) {",
            "if (mediaWatchdogKey == callKey) stopMediaWatchdog()"
        )
        assertTrue("call-end boundary clears the marker", end.contains("telecomServiceUnmuted = false"))
    }

    @Test
    fun incallService_forwardsFalseEchoToManager() {
        assertTrue(
            "false echo must reach the manager stale-binding guard",
            incallSource.contains("manager.onMuteStateChanged(this, muted)")
        )
        assertTrue(
            "stale-binding guard mirrors onAudioStateChanged",
            cellularSource.contains("onMuteStateChanged dropped: stale-binding")
        )
    }

    // ------------------------------------------------- answer-entry clear sites

    @Test
    fun sipAnswerEntry_clearsStaleMarkerBeforePublishAndDispatch() {
        val answer = section(
            coordinatorSource,
            "fun answerSipCall(callId: String, withVideo: Boolean = false) {",
            "fun setSipVideoWindows"
        )
        assertTrue("SIP answer entry clears the marker", answer.contains("telecomServiceUnmuted = false"))
        val clearAt = answer.indexOf("telecomServiceUnmuted = false")
        assertTrue("clear site present", clearAt >= 0)
        val publishAt = answer.indexOf("SipCallTransitions.answer(info, callId, canVideo)")
        assertTrue("answer publish seam present", publishAt >= 0)
        assertTrue("clear precedes the answer publish", clearAt < publishAt)
        val ringAt = answer.indexOf("incomingRing.answered(SIP_RING_OWNER_PREFIX + callId)")
        assertTrue("ring-owner publish present", ringAt >= 0)
        assertTrue("clear precedes the ring-owner publish", clearAt < ringAt)
        val activeAt = answer.indexOf("sipConnections[callId]?.setActive()")
        assertTrue("connection setActive present", activeAt >= 0)
        assertTrue("clear precedes setActive", clearAt < activeAt)
        val dispatchAt = answer.indexOf("engine?.answer(callId, withVideo = canVideo)")
        assertTrue("engine answer dispatch present", dispatchAt >= 0)
        assertTrue("clear precedes the engine answer dispatch", clearAt < dispatchAt)
    }

    @Test
    fun sipAnswerEntry_coversTelecomUiAnswerToo() {
        // Telecom-UI SIP answer (system incoming UI / headset) dispatches
        // Connection.onAnswer on the self-managed connection, which funnels into
        // the same answerSipCall head clear as the app-UI button path.
        val voip = section(
            connectionSource,
            "override fun onAnswer()",
            "override fun onReject()"
        )
        assertTrue("Telecom-UI SIP answer must funnel into answerSipCall", voip.contains("answerSipCall(it)"))
    }

    @Test
    fun cellularAnswerEntry_clearsStaleMarkerBeforeDispatch() {
        val branch = section(
            coordinatorSource,
            "fun answerCurrentOrById(",
            "fun declineCurrentOrById("
        )
        assertTrue("cellular answer branch clears the marker", branch.contains("telecomServiceUnmuted = false"))
        val clearAt = branch.indexOf("telecomServiceUnmuted = false")
        assertTrue("clear site present", clearAt >= 0)
        val branchAt = branch.indexOf("CallTransportType.CELLULAR -> {")
        assertTrue("CELLULAR branch present", branchAt >= 0)
        assertTrue("clear sits inside the CELLULAR branch", branchAt < clearAt)
        val dispatchAt = branch.indexOf("cellularCallManager.answer(callId)")
        assertTrue("cellular answer dispatch present", dispatchAt >= 0)
        assertTrue("clear precedes the cellular answer dispatch", clearAt < dispatchAt)
    }

    @Test
    fun existingClearSites_unchanged() {
        // The six pre-existing clear sites survive untouched next to the two
        // answer-entry clears (guards the artefact windows this fix extends).
        val dial = section(
            coordinatorSource,
            "asSecondaryLeg: Boolean = false",
            "leaveQuietSipCallToDial()"
        )
        assertTrue("dial entry still clears", dial.contains("telecomServiceUnmuted = false"))
        val incoming = section(
            coordinatorSource,
            "fun acceptIncomingConnection(callId: String, conn: VoipConnection): Boolean {",
            "val current = _sipActiveCall.value"
        )
        assertTrue("incoming creation still clears", incoming.contains("telecomServiceUnmuted = false"))
        val echo = section(
            coordinatorSource,
            "fun onInCallServiceMuteEcho()",
            "sipConnections[id]?.recordTelecomMutedAck()"
        )
        assertTrue("true echo still clears before acking", echo.contains("telecomServiceUnmuted = false"))
        val toggle = section(
            coordinatorSource,
            "private fun toggleSipMute()",
            "val next = !info.isMuted"
        )
        assertTrue("app toggle still clears", toggle.contains("telecomServiceUnmuted = false"))
        val hold = section(
            coordinatorSource,
            "fun setSipHold(callId: String, hold: Boolean",
            "val operation = if (hold) \"hold\" else \"resume\""
        )
        assertTrue("hold/resume entry still clears", hold.contains("telecomServiceUnmuted = false"))
        val end = section(
            coordinatorSource,
            "private fun clearSipActiveCall(callKey: String) {",
            "if (mediaWatchdogKey == callKey) stopMediaWatchdog()"
        )
        assertTrue("call-end boundary still clears", end.contains("telecomServiceUnmuted = false"))
    }
}
