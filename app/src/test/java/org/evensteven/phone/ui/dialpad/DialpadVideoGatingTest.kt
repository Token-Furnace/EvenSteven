package org.evensteven.phone.ui.dialpad

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.routing.SipTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1262: video must not be offered on lines that cannot do video.
 * Host tests for the dialpad decision gates: account video permission off,
 * audio-only provider domain, or a previous media-rejected (488/415/606)
 * outgoing video invite all hide the video offer; an all-clear line shows it;
 * switching the selected line flips visibility with the decision recompute.
 */
class DialpadVideoGatingTest {

    private val simId = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0)
    private val capableId = CallLineId.Sip("sip_capable")
    private val videoOffId = CallLineId.Sip("sip_video_off")
    private val refusedId = CallLineId.Sip("sip_refused")

    private val sim = SimLineDescriptor(simId, 0, "Carrier A", customName = "Personal", phoneNumber = "+12025550101")

    private fun sip(accountId: String, domain: String, videoEnabled: Boolean = true) = SipLineDescriptor(
        accountId = accountId,
        displayName = "Line $accountId",
        username = "101",
        domain = domain,
        enabled = true,
        registrationState = RegistrationState.REGISTERED,
        registrationDetail = "OK",
        videoEnabled = videoEnabled
    )

    private val capable = sip(capableId.accountId, "pbx.lab.example.net")
    private val videoOff = sip(videoOffId.accountId, "pbx.lab.example.net", videoEnabled = false)
    private val refused = sip(refusedId.accountId, "pbx.lab.example.net", videoEnabled = false)

    private val emergencyDetector = EmergencyNumberDetector { it in setOf("112", "911") }

    private fun lines(vararg sips: SipLineDescriptor) = AvailableLinesSnapshot(sims = listOf(sim), sips = sips.toList())

    private fun singleStateFor(
        rawNumber: String,
        lines: AvailableLinesSnapshot,
        selectedLineId: CallLineId?,
        isEmergencyNumber: Boolean = false
    ): DialpadSingleButtonState = dialpadSingleButtonState(
        rawNumber = rawNumber,
        resolved = resolveDialpadLines(lines, selectedLineId),
        callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
        isSipLikeInput = SipTarget.looksLikeSipTarget(rawNumber),
        isEmergencyNumber = isEmergencyNumber,
        forceEmergencyViaSim = false,
        listTapBehavior = ListTapBehavior.SMART_REMEMBER,
        sessionPickedLine = false
    )

    @Test
    fun allClearLine_showsSipAudioVideoButtons() {
        val state = singleStateFor("200", lines(capable), capableId)
        assertTrue(state.showSipAudioVideoButtons)
    }

    @Test
    fun videoOffAccount_hidesSipAudioVideoButtons() {
        val state = singleStateFor("200", lines(videoOff), videoOffId)
        assertFalse(state.showSipAudioVideoButtons)
    }

    @Test
    fun refusedVideoAccount_hidesSipAudioVideoButtons() {
        val state = singleStateFor("200", lines(refused), refusedId)
        assertFalse(state.showSipAudioVideoButtons)
    }

    @Test
    fun refusedVideoOtherAccount_keepsSipAudioVideoButtons() {
        val state = singleStateFor("200", lines(capable, refused), capableId)
        assertTrue(state.showSipAudioVideoButtons)
    }

    @Test
    fun lineSwitch_flipsVisibilityWithDecisionRecompute() {
        val both = lines(capable, videoOff)
        val onCapable = singleStateFor("200", both, capableId)
        assertTrue(onCapable.showSipAudioVideoButtons)
        val onVideoOff = singleStateFor("200", both, videoOffId)
        assertFalse(onVideoOff.showSipAudioVideoButtons)
    }

    @Test
    fun emergencyNumber_unchanged_hidesButtonsEitherWay() {
        val emergency = dialpadIsEmergency("911", emergencyDetector)
        assertTrue(emergency)
        val state = singleStateFor("911", lines(capable), capableId, isEmergencyNumber = true)
        assertFalse("emergency keeps hiding the SIP Audio/Video pair", state.showSipAudioVideoButtons)
        val stateRefused = singleStateFor("911", lines(refused), refusedId, isEmergencyNumber = true)
        assertFalse(stateRefused.showSipAudioVideoButtons)
    }

    @Test
    fun decideSelectedSipCall_clampsVideoOnIncapableLine() {
        fun inputFor(sipLine: SipLineDescriptor, lineId: CallLineId.Sip): DialpadActionInput {
            val snap = lines(sipLine)
            return DialpadActionInput(
                rawNumber = "200",
                lines = snap,
                resolved = resolveDialpadLines(snap, lineId),
                callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
                isSipLikeInput = false,
                isEmergencyNumber = false,
                forceEmergencyViaSim = false,
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                sessionPickedLine = false
            )
        }
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = videoOffId, displayName = "200", withVideo = false),
            decideSelectedSipCall(inputFor(videoOff, videoOffId), withVideo = true)
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = refusedId, displayName = "200", withVideo = false),
            decideSelectedSipCall(inputFor(refused, refusedId), withVideo = true)
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = capableId, displayName = "200", withVideo = true),
            decideSelectedSipCall(inputFor(capable, capableId), withVideo = true)
        )
    }

    @Test
    fun dualSipVideoAllowed_gatesPerLine() {
        assertTrue(
            dialpadDualSipVideoAllowed(
                lines = lines(capable),
                resolved = resolveDialpadLines(lines(capable), capableId),
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                sessionPickedLine = false
            )
        )
        assertFalse(
            dialpadDualSipVideoAllowed(
                lines = lines(videoOff),
                resolved = resolveDialpadLines(lines(videoOff), videoOffId),
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                sessionPickedLine = false
            )
        )
        assertFalse(
            dialpadDualSipVideoAllowed(
                lines = lines(refused),
                resolved = resolveDialpadLines(lines(refused), refusedId),
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                sessionPickedLine = false,

            )
        )
        assertTrue(
            dialpadDualSipVideoAllowed(
                lines = lines(capable, capable.copy(accountId = "sip_other")),
                resolved = resolveDialpadLines(lines(capable, capable.copy(accountId = "sip_other")), null),
                listTapBehavior = ListTapBehavior.ALWAYS_ASK,
                sessionPickedLine = false
            )
        )
        // Planner change (2): under always-ask the video offer exists when ANY
        // enabled SIP line can do video; the pick dialog then lists only the
        // capable lines for a video call.
        assertTrue(
            dialpadDualSipVideoAllowed(
                lines = lines(capable, videoOff),
                resolved = resolveDialpadLines(lines(capable, videoOff), null),
                listTapBehavior = ListTapBehavior.ALWAYS_ASK,
                sessionPickedLine = false
            )
        )
        assertFalse(
            dialpadDualSipVideoAllowed(
                lines = lines(videoOff, sip(videoOffId.accountId + "x", "pbx.lab.example.net", videoEnabled = false)),
                resolved = resolveDialpadLines(lines(videoOff), videoOffId),
                listTapBehavior = ListTapBehavior.ALWAYS_ASK,
                sessionPickedLine = false
            )
        )
    }

    @Test
    fun decideDualSipCall_askFlowKeepsVideoWhenAnyLineCanDoVideo() {
        fun inputForAsk(lines: AvailableLinesSnapshot): DialpadActionInput = DialpadActionInput(
            rawNumber = "200",
            lines = lines,
            resolved = resolveDialpadLines(lines, null),
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            isSipLikeInput = false,
            isEmergencyNumber = false,
            forceEmergencyViaSim = false,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false
        )
        // Planner change (2): any enabled SIP line can do video -> the ask keeps video.
        assertEquals(
            DialAction.AskLine(number = "200", displayName = "200", filterKind = LineTransportKind.SIP, withVideo = true),
            decideDualSipCall(inputForAsk(lines(capable, videoOff)), withVideo = true)
        )
        // No capable line at all -> the ask drops video (button hidden anyway).
        assertEquals(
            DialAction.AskLine(number = "200", displayName = "200", filterKind = LineTransportKind.SIP, withVideo = false),
            decideDualSipCall(
                inputForAsk(lines(videoOff, sip(videoOffId.accountId + "x", "pbx.lab.example.net", videoEnabled = false))),
                withVideo = true
            )
        )
        // Audio ask never carries video.
        assertEquals(
            DialAction.AskLine(number = "200", displayName = "200", filterKind = LineTransportKind.SIP, withVideo = false),
            decideDualSipCall(inputForAsk(lines(capable, videoOff)), withVideo = false)
        )
    }
}
