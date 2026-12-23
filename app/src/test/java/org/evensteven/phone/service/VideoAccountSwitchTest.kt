package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.ui.components.linePickerContent
import org.evensteven.phone.ui.components.linePickerSipSelectable
import org.evensteven.phone.ui.incall.InCallLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750 Part B: the per-account Video switch is enforced by the call
 * logic. Every path is checked with the switch off and on. The coordinator
 * needs an Android runtime, so its wiring is pinned from source (precedent:
 * CrossTransportCoordinatorOrderingTest); the decisions themselves run here.
 */
class VideoAccountSwitchTest {

    private fun source(path: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$path"),
        File("app/src/main/java/org/evensteven/phone/$path")
    ).first { it.exists() }.readText()

    private val coordinator = source("service/UnifiedCallCoordinator.kt")

    private fun section(start: String, end: String): String {
        assertTrue("missing '$start'", coordinator.contains(start))
        return coordinator.substringAfter(start).substringBefore(end)
    }

    private fun call(video: Boolean, phase: CallPhase = CallPhase.ACTIVE) = UnifiedCallInfo(
        callId = "c1",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "line",
        remoteNumber = "600",
        remoteName = "Echo",
        isIncoming = true,
        phase = phase,
        incomingVideoOffer = true,
        videoEnabled = video
    )

    // ------------------------------------------------------------ dial, answer

    @Test
    fun videoIsSentOnlyWhenAskedForAndSwitchedOn() {
        assertTrue(SipCallTransitions.videoAllowed(accountVideoEnabled = true, requested = true))
        assertFalse(SipCallTransitions.videoAllowed(accountVideoEnabled = false, requested = true))
        assertFalse(SipCallTransitions.videoAllowed(accountVideoEnabled = true, requested = false))
        assertFalse(SipCallTransitions.videoAllowed(accountVideoEnabled = false, requested = false))
    }

    @Test
    fun answerWithVideo_switchOff_stillAnswersWithAudio() {
        for (on in listOf(false, true)) {
            val ringing = call(on, CallPhase.INCOMING)
            val canVideo = SipCallTransitions.videoAllowed(ringing.videoEnabled, true)
            val answered = SipCallTransitions.answer(ringing, "c1", canVideo)!!
            assertEquals(CallPhase.CONNECTING, answered.phase)
            assertEquals(on, answered.localVideoEnabled)
            assertEquals(on, answered.videoEnabled)
        }
    }

    @Test
    fun dial_gatesOnTheSwitch_andNeverDropsTheCall() {
        val dial = section("private fun initiateSipOutgoing(", "fun acceptIncomingConnection")
        assertTrue(dial.contains("videoAllowed(account.videoEnabled, withVideo)"))
        assertTrue(dial.contains("videoEnabled = account.videoEnabled"))
        assertTrue(dial.contains("eng.makeCall(account.id, number, withVideo = canVideo)"))
    }

    @Test
    fun answer_gatesOnThePinnedSwitch() {
        val answer = section("fun answerSipCall(", "fun setSipVideoWindows")
        assertTrue(answer.contains("videoAllowed(info.videoEnabled, withVideo)"))
        assertTrue(answer.contains("engine?.answer(callId, withVideo = canVideo)"))
    }

    // ------------------------------------------------------------ mid-call

    @Test
    fun midCallEnable_isRefused_butDisableIsNot() {
        val toggle = section("fun toggleSipVideo()", "fun respondToRemoteVideoUpgrade")
        assertTrue(toggle.contains("!info.localVideoEnabled && (!info.videoEnabled ||"))
        // Turning off with the switch off still works.
        val on = call(false).copy(localVideoEnabled = true)
        assertFalse(SipCallTransitions.toggleVideo(on, false)!!.nextEnabled)
    }

    @Test
    fun acceptBecomesDecline_whenSwitchOff() {
        val respond = section("fun respondToRemoteVideoUpgrade(accept: Boolean)", "fun switchSipCamera")
        assertTrue(respond.contains("videoAllowed(info.videoEnabled, accept)"))
        assertTrue(respond.contains("respondToVideoUpgrade(info, accepted, hasPermission)"))
        for (on in listOf(false, true)) {
            val info = call(on)
            val accepted = SipCallTransitions.videoAllowed(info.videoEnabled, true)
            val result = SipCallTransitions.respondToVideoUpgrade(info, accepted, true)!!
            assertEquals(on, result.canAccept)
            assertFalse(result.info.incomingVideoOffer)
            assertEquals(CallPhase.ACTIVE, result.info.phase)
        }
    }

    @Test
    fun remoteRequest_isDeclinedAtOnce_onlyWhenSwitchOff() {
        assertTrue(SipCallTransitions.shouldDeclineVideoOffer(call(false), true))
        assertTrue(SipCallTransitions.shouldDeclineVideoOffer(call(false, CallPhase.ON_HOLD), true))
        assertFalse(SipCallTransitions.shouldDeclineVideoOffer(call(true), true))
        assertFalse(SipCallTransitions.shouldDeclineVideoOffer(call(false), false))
        // A ringing call's offer is answered by answering, not by a re-INVITE reply.
        assertFalse(SipCallTransitions.shouldDeclineVideoOffer(call(false, CallPhase.INCOMING), true))
        val handler = section("override fun onCallVideoStateChanged(", "override fun onSipCameraNotWorking")
        assertTrue(handler.contains("shouldDeclineVideoOffer(info, incomingVideoOffer)"))
        assertTrue(handler.contains("if (declineOffer) engine?.respondToRemoteVideoUpgrade(callKey, false)"))
    }

    // ------------------------------------------------------------ surfaces

    @Test
    fun inCallSurfaces_followTheSwitch() {
        for (on in listOf(false, true)) {
            assertEquals(on, InCallLogic.shouldShowAnswerWithVideo(call(on, CallPhase.INCOMING)))
            assertEquals(on, InCallLogic.shouldShowIncomingVideoUpgradeBanner(call(on)))
            // Owner rule: account Video off (and not a voip.ms audio-only line) shows
            // the tile greyed/disabled (visible), never hidden. Local video on stays visible.
            assertTrue(InCallLogic.shouldShowVideoTile(on, localVideoEnabled = false, videoUnavailableAudioOnlyProvider = false))
            assertTrue(InCallLogic.shouldShowVideoTile(on, localVideoEnabled = true, videoUnavailableAudioOnlyProvider = false))
            // Exception (b): voip.ms line with Video off -> no video button at all.
            assertEquals(on, InCallLogic.shouldShowVideoTile(on, localVideoEnabled = false, videoUnavailableAudioOnlyProvider = true))
        }
        val screen = source("ui/incall/InCallScreen.kt")
        assertTrue(screen.contains("InCallLogic.shouldShowAnswerWithVideo(call)"))
        assertTrue(screen.contains("InCallLogic.shouldShowIncomingVideoUpgradeBanner(call)"))
        assertTrue(screen.contains("InCallLogic.shouldShowVideoTile("))
        assertTrue(
            source("service/SipForegroundService.kt")
                .contains("InCallLogic.shouldShowAnswerWithVideo(call)")
        )
    }

    @Test
    fun linePicker_videoCall_cannotPickASwitchOffAccount() {
        fun sip(id: String, video: Boolean) = SipLineDescriptor(
            accountId = id,
            displayName = id,
            username = id,
            domain = "example.org",
            enabled = true,
            registrationState = RegistrationState.REGISTERED,
            videoEnabled = video
        )
        val off = sip("off", false)
        val on = sip("on", true)
        assertFalse(linePickerSipSelectable(off, withVideo = true))
        assertTrue(linePickerSipSelectable(on, withVideo = true))
        assertTrue(linePickerSipSelectable(off, withVideo = false))
        assertTrue(linePickerSipSelectable(on, withVideo = false))
        // The row stays listed; only picking it is blocked.
        val content = linePickerContent(AvailableLinesSnapshot(sims = emptyList(), sips = listOf(off, on)))
        assertEquals(2, content.enabledSips.size)
        assertTrue(source("ui/MainActivity.kt").contains("withVideo = pick.withVideo"))
    }
}
