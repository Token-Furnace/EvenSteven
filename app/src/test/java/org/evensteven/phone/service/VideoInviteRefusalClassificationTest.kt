package org.evensteven.phone.service

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1262: the 488/415/606 video-refusal memory must record exactly the
 * refusals of an outgoing video invite - following the existing classification
 * ([SipEndReason.isMediaRejection] plus the never-connected outgoing video call
 * facts) - and nothing else.
 */
class VideoInviteRefusalClassificationTest {

    private fun outgoingVideo(connectedAtMs: Long = 0L, isVideoCall: Boolean = true) = UnifiedCallInfo(
        callId = "call-1",
        transportType = CallTransportType.SIP,
        lineId = CallLineId.Sip("sip_line"),
        lineLabel = "Line",
        remoteNumber = "200",
        remoteName = "",
        isIncoming = false,
        connectedAtMs = connectedAtMs,
        isVideoCall = isVideoCall
    )

    @Test
    fun mediaRejectedVideoInvite_isRecorded() {
        assertTrue(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(), "SIP 488 Not Acceptable Here", locallyEnded = false
            )
        )
        assertTrue(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(), "415 Unsupported Media Type", locallyEnded = false
            )
        )
        assertTrue(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(), "606 Not Acceptable", locallyEnded = false
            )
        )
    }

    @Test
    fun otherFinalsAreNotRecorded() {
        assertFalse(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(), "SIP 486 Busy Here", locallyEnded = false
            )
        )
        assertFalse(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(), "SIP 487 Request Terminated", locallyEnded = false
            )
        )
        assertFalse(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(), "SIP 503 Service Unavailable", locallyEnded = false
            )
        )
        assertFalse(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(), "Call ended normally", locallyEnded = false
            )
        )
    }

    @Test
    fun audioCallRefusalIsNotRecorded() {
        assertFalse(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(isVideoCall = false), "SIP 488 Not Acceptable Here", locallyEnded = false
            )
        )
    }

    @Test
    fun connectedCallReinviteRefusalIsNotRecorded() {
        assertFalse(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(connectedAtMs = 1234L), "SIP 488 Not Acceptable Here", locallyEnded = false
            )
        )
    }

    @Test
    fun locallyEndedRefusalIsNotRecorded() {
        assertFalse(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                outgoingVideo(), "SIP 488 Not Acceptable Here", locallyEnded = true
            )
        )
    }

    @Test
    fun incomingRefusalIsNotRecorded() {
        val incoming = outgoingVideo().copy(isIncoming = true)
        assertFalse(
            SipCallTransitions.outgoingVideoInviteMediaRefused(
                incoming, "SIP 488 Not Acceptable Here", locallyEnded = false
            )
        )
    }

    @Test
    fun unknownCallIsNotRecorded() {
        assertFalse(
            SipCallTransitions.outgoingVideoInviteMediaRefused(null, "SIP 488 Not Acceptable Here", locallyEnded = false)
        )
    }
}
