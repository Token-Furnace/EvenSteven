package org.evensteven.phone.ui.dialpad

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.sip.VideoButtonReason
import org.evensteven.phone.sip.VideoButtonState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750 Part B slice 4: pure dialpad video-button gating derivation.
 * Inputs are sourced from the same [AvailableLinesSnapshot] Part A uses;
 * the shared [org.evensteven.phone.sip.videoButtonEligibility] predicate
 * (slice 2) decides HIDDEN/GREY/VISIBLE.
 */
class DialpadVideoGatingTest {

    private fun sip(
        id: String = "sip-1",
        enabled: Boolean = true,
        registered: Boolean = true,
        video: Boolean = true,
    ) = SipLineDescriptor(
        accountId = id,
        displayName = id,
        username = "u",
        domain = "pbx.example.com",
        enabled = enabled,
        registrationState = if (registered) RegistrationState.REGISTERED else RegistrationState.UNREGISTERED,
        videoEnabled = video,
    )

    private val simId = CallLineId.Sim(
        "com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0,
    )

    private fun lines(
        sips: List<SipLineDescriptor> = listOf(sip()),
        sims: List<SimLineDescriptor> = listOf(
            SimLineDescriptor(simId, 0, "SIM 1"),
        ),
    ) = AvailableLinesSnapshot(sims = sims, sips = sips)

    @Test
    fun noVideoAccountHidesButtonInBothModes() {
        val l = lines(sips = listOf(sip(video = false)))
        val dual = dialpadVideoButtonEligibility(l, DialpadCallButtonMode.SIM_AND_SIP, null)
        assertEquals(VideoButtonState.HIDDEN, dual.state)
        assertNull(dual.reason)
        val selected = dialpadVideoButtonEligibility(
            l, DialpadCallButtonMode.SELECTED_LINE, CallLineId.Sip("sip-1"),
        )
        assertEquals(VideoButtonState.HIDDEN, selected.state)
    }

    @Test
    fun dualModeUsesSipPickOnlineAndCapable() {
        // Video SIP registered -> visible.
        val ok = dialpadVideoButtonEligibility(lines(), DialpadCallButtonMode.SIM_AND_SIP, null)
        assertEquals(VideoButtonState.VISIBLE, ok.state)
        assertNull(ok.reason)

        // The picked (first registered) SIP has video OFF while another
        // video SIP exists offline -> NOT_VIDEO_LINE for the dialed pick.
        val l = lines(
            sips = listOf(
                sip(id = "sip-1", video = false),
                sip(id = "sip-2", registered = false, video = true),
            ),
        )
        val r = dialpadVideoButtonEligibility(l, DialpadCallButtonMode.SIM_AND_SIP, null)
        assertEquals(VideoButtonState.GREY, r.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, r.reason)
    }

    @Test
    fun dualModeJudgesTheLineReallyDialled() {
        fun state(aVideo: Boolean, behavior: ListTapBehavior, picked: Boolean = false) =
            dialpadVideoButtonEligibility(
                lines(sips = listOf(sip(id = "a", video = aVideo), sip(id = "b", video = !aVideo))),
                DialpadCallButtonMode.SIM_AND_SIP,
                CallLineId.Sip("b"),
                behavior,
                picked,
            ).state

        // B is selected, so B decides, whatever the first line allows.
        assertEquals(VideoButtonState.GREY, state(true, ListTapBehavior.SMART_REMEMBER))
        assertEquals(VideoButtonState.VISIBLE, state(false, ListTapBehavior.SMART_REMEMBER))
        assertEquals(VideoButtonState.GREY, state(true, ListTapBehavior.ALWAYS_ASK, picked = true))
        // Asking: the picker offers the video line, so the button stays usable.
        assertEquals(VideoButtonState.VISIBLE, state(true, ListTapBehavior.ALWAYS_ASK))
        assertEquals(VideoButtonState.VISIBLE, state(false, ListTapBehavior.ALWAYS_ASK))
    }

    @Test
    fun dualModeVideoSipOfflineGreysOffline() {
        val l = lines(sips = listOf(sip(registered = false, video = true)))
        val r = dialpadVideoButtonEligibility(l, DialpadCallButtonMode.SIM_AND_SIP, null)
        assertEquals(VideoButtonState.GREY, r.state)
        assertEquals(VideoButtonReason.OFFLINE, r.reason)
    }

    @Test
    fun selectedSipModeFollowsSelectedLine() {
        val l = lines(
            sips = listOf(
                sip(id = "sip-1", video = true),
                sip(id = "sip-2", video = false),
            ),
        )
        val on = dialpadVideoButtonEligibility(
            l, DialpadCallButtonMode.SELECTED_LINE, CallLineId.Sip("sip-1"),
        )
        assertEquals(VideoButtonState.VISIBLE, on.state)

        // Selected line is a non-video SIP -> grey NOT_VIDEO_LINE even
        // though another video account exists.
        val notVideo = dialpadVideoButtonEligibility(
            l, DialpadCallButtonMode.SELECTED_LINE, CallLineId.Sip("sip-2"),
        )
        assertEquals(VideoButtonState.GREY, notVideo.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, notVideo.reason)

        // Selected video SIP offline -> grey OFFLINE.
        val l2 = lines(sips = listOf(sip(registered = false, video = true)))
        val off = dialpadVideoButtonEligibility(
            l2, DialpadCallButtonMode.SELECTED_LINE, CallLineId.Sip("sip-1"),
        )
        assertEquals(VideoButtonState.GREY, off.state)
        assertEquals(VideoButtonReason.OFFLINE, off.reason)
    }

    @Test
    fun selectedSimGreysNotVideoLineWhenVideoAccountExists() {
        val r = dialpadVideoButtonEligibility(
            lines(), DialpadCallButtonMode.SELECTED_LINE, simId,
        )
        assertEquals(VideoButtonState.GREY, r.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, r.reason)
    }

    @Test
    fun disabledVideoAccountDoesNotCountAsHasVideo() {
        val l = lines(sips = listOf(sip(enabled = false, video = true)))
        val r = dialpadVideoButtonEligibility(l, DialpadCallButtonMode.SIM_AND_SIP, null)
        assertEquals(VideoButtonState.HIDDEN, r.state)
    }

    @Test
    fun missingSelectedLineFallsBackSafe() {
        // Unknown selection: no capable line -> grey, never visible.
        val r = dialpadVideoButtonEligibility(
            lines(), DialpadCallButtonMode.SELECTED_LINE, CallLineId.Sip("gone"),
        )
        assertEquals(VideoButtonState.GREY, r.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, r.reason)
    }

    @Test
    fun noVideoReasonWhenTheCallSurfaceHasNoVideoButton() {
        fun shown(mode: DialpadCallButtonMode, selected: CallLineId?): Boolean = dialpadHasVideoButton(
            mode,
            dialpadSingleButtonState(
                rawNumber = "5551234",
                resolved = resolveDialpadLines(lines(), selected),
                callButtonMode = mode,
                isSipLikeInput = false,
                isEmergencyNumber = false,
                forceEmergencyViaSim = true,
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                sessionPickedLine = false,
            ),
        )
        // A plain SIM call (or no line) must not show "This line has no video".
        assertFalse(shown(DialpadCallButtonMode.SELECTED_LINE, simId))
        assertFalse(shown(DialpadCallButtonMode.SELECTED_LINE, null))
        assertTrue(shown(DialpadCallButtonMode.SELECTED_LINE, CallLineId.Sip("sip-1")))
        assertTrue(shown(DialpadCallButtonMode.SIM_AND_SIP, simId))
    }
}
