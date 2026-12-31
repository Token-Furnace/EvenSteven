package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoWindowTeardownRegressionTest {

    private fun sipCall(
        phase: CallPhase,
        localVideoEnabled: Boolean,
        isVideoCall: Boolean = true,
    ): UnifiedCallInfo = UnifiedCallInfo(
        callId = "call-1582",
        transportType = CallTransportType.SIP,
        lineId = CallLineId.Sip("sip-1"),
        lineLabel = "SIP",
        remoteNumber = "1002",
        remoteDisplayName = "Lab",
        direction = CallDirection.OUTGOING,
        phase = phase,
        localVideoEnabled = localVideoEnabled,
        isVideoCall = isVideoCall,
    )

    @Test
    fun `1582 keeps SIP video preview bound on destroy while local video is active`() {
        val activeVideo = sipCall(phase = CallPhase.ACTIVE, localVideoEnabled = true)
        assertFalse(InCallLogic.shouldUnbindVideoWindowsOnDestroy(activeVideo))
    }

    @Test
    fun `1582 unbinds preview on destroy when call ended or local video is off`() {
        val ended = sipCall(phase = CallPhase.ENDED, localVideoEnabled = true)
        val audioOnly = sipCall(phase = CallPhase.ACTIVE, localVideoEnabled = false, isVideoCall = false)
        assertTrue(InCallLogic.shouldUnbindVideoWindowsOnDestroy(ended))
        assertTrue(InCallLogic.shouldUnbindVideoWindowsOnDestroy(audioOnly))
        assertTrue(InCallLogic.shouldUnbindVideoWindowsOnDestroy(null))
    }

    @Test
    fun `1582 does not keep bind for non-SIP primary`() {
        val gsm = sipCall(phase = CallPhase.ACTIVE, localVideoEnabled = true).copy(
            transportType = CallTransportType.CELLULAR,
            lineId = CallLineId.Cellular("sub-1"),
        )
        assertTrue(InCallLogic.shouldUnbindVideoWindowsOnDestroy(gsm))
    }
}
