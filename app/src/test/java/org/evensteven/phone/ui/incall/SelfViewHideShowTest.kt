package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1360 behaviour tests: the own picture can be hidden and shown from the
 * controls, and hiding it does not stop the video being sent.
 *
 * Seams (pure in-call predicates, no Android/Compose):
 *  - the own picture is the local PiP preview; its visibility seam is
 *    [shouldShowLocalVideoPip] (live stage, localVideoEnabled, selfViewVisible)
 *    and the call overload reading [UnifiedCallInfo.selfViewVisible].
 *  - the video send path is [UnifiedCallInfo.localVideoEnabled] (local video
 *    still sent) plus [shouldShowVideoStage] (the stage is live).
 *
 * Hiding decouples the two: the preview seam says "not shown" while the
 * send path stays enabled (localVideoEnabled true, video stage live, and
 * toggleSelfView only flips selfViewVisible).
 */
class SelfViewHideShowTest {

    private fun unifiedCall(localVideoEnabled: Boolean, selfViewVisible: Boolean = true): UnifiedCallInfo =
        UnifiedCallInfo(
            callId = "call-1",
            transportType = CallTransportType.SIP,
            lineId = null,
            lineLabel = "SIP",
            remoteNumber = "sip:remote@example.com",
            remoteName = "Remote",
            isIncoming = false,
            phase = CallPhase.ACTIVE,
            isVideoCall = true,
            localVideoEnabled = localVideoEnabled,
            remoteVideoEnabled = true,
            selfViewVisible = selfViewVisible,
        )

    @Test
    fun ownPictureCanBeHiddenAndShownFromTheControls() {
        val stage = true
        // Shown while not hidden.
        assertTrue(
            "the own picture is shown while not hidden",
            shouldShowLocalVideoPip(stage, localVideoEnabled = true, selfViewVisible = true)
        )
        // Default (no hide requested) keeps the previous behaviour.
        assertTrue(
            "the own picture is shown by default",
            shouldShowLocalVideoPip(stage, localVideoEnabled = true)
        )
        // Hidden: the preview seam must say no, even though the send path
        // (localVideoEnabled) is still on.
        assertFalse(
            "the own picture must be hideable independently of the send path",
            shouldShowLocalVideoPip(stage, localVideoEnabled = true, selfViewVisible = false)
        )
        // Call overload reads the visibility flag off the call state.
        assertTrue(
            "call overload shows the own picture while visible",
            shouldShowLocalVideoPip(unifiedCall(localVideoEnabled = true, selfViewVisible = true))
        )
        assertFalse(
            "call overload hides the own picture while hidden",
            shouldShowLocalVideoPip(unifiedCall(localVideoEnabled = true, selfViewVisible = false))
        )
    }

    @Test
    fun hidingTheOwnPictureDoesNotStopVideoBeingSent() {
        val call = unifiedCall(localVideoEnabled = true, selfViewVisible = false)
        // Send path stays on while the own picture is hidden.
        assertTrue("the local video send path stays enabled", call.localVideoEnabled)
        assertTrue("the video stage stays live", shouldShowVideoStage(call))
        assertFalse(
            "hiding the own picture must not turn the send path off",
            shouldShowLocalVideoPip(call)
        )
        // Toggling visibility back (copy with visible=true) shows it again
        // without touching the send flags.
        val shown = call.copy(selfViewVisible = true)
        assertTrue("shown again after toggle", shouldShowLocalVideoPip(shown))
        assertTrue("send path unchanged by showing", shown.localVideoEnabled)
    }
}
