package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Issue #489 T2: pure mapping from javap-verified Linphone 5.4.129 values into
 * the snapshot extensions. Absence must stay null, never a zero guess.
 */
class LinphoneStatsMappingTest {

    @Test
    fun directionTokensAreStableUpperSnake() {
        assertEquals("SEND_RECV", LinphoneStatsMapping.directionToken("SendRecv"))
        assertEquals("SEND_ONLY", LinphoneStatsMapping.directionToken("SendOnly"))
        assertEquals("RECV_ONLY", LinphoneStatsMapping.directionToken("RecvOnly"))
        assertEquals("INACTIVE", LinphoneStatsMapping.directionToken("Inactive"))
    }

    @Test
    fun invalidOrUnknownDirectionIsWithheld() {
        assertNull(LinphoneStatsMapping.directionToken(null))
        assertNull(LinphoneStatsMapping.directionToken(""))
        assertNull(LinphoneStatsMapping.directionToken("Invalid"))
        assertNull(LinphoneStatsMapping.directionToken("SomethingNew"))
    }

    @Test
    fun cameraFacingUsesTheExistingDeviceNameEvidence() {
        assertEquals("front", LinphoneStatsMapping.cameraFacing("Android video capture: camera2, facing=1"))
        assertEquals("back", LinphoneStatsMapping.cameraFacing("Android video capture: camera2, facing=0"))
        assertEquals("front", LinphoneStatsMapping.cameraFacing("Front Camera"))
        assertEquals("back", LinphoneStatsMapping.cameraFacing("Rear Camera"))
    }

    @Test
    fun noDeviceIsNullButUnclassifiableDeviceIsUnknown() {
        assertNull(LinphoneStatsMapping.cameraFacing(null))
        assertNull(LinphoneStatsMapping.cameraFacing("  "))
        assertEquals("unknown", LinphoneStatsMapping.cameraFacing("Some Capture Device"))
    }

    @Test
    fun bitrateSumsReportedDirections() {
        assertEquals(50f, LinphoneStatsMapping.aggregateBitrateKbps(30f, 20f, null, null))
        assertEquals(80f, LinphoneStatsMapping.aggregateBitrateKbps(30f, 20f, 20f, 10f))
    }

    @Test
    fun bitrateNullOnlyWhenNothingReported() {
        assertNull(LinphoneStatsMapping.aggregateBitrateKbps(null, null, null, null))
        assertEquals(0f, LinphoneStatsMapping.aggregateBitrateKbps(0f, 0f, null, null))
    }

    @Test
    fun bitrateClampsNegativeValues() {
        assertEquals(10f, LinphoneStatsMapping.aggregateBitrateKbps(-5f, 10f, null, null))
    }

    @Test
    fun packetLossKeepsARealZero() {
        // #819: audio count alone, never summed with video.
        assertNull(LinphoneStatsMapping.cumulativePacketLoss(null))
        assertEquals(0, LinphoneStatsMapping.cumulativePacketLoss(0))
        assertEquals(3, LinphoneStatsMapping.cumulativePacketLoss(3))
        assertEquals(0, LinphoneStatsMapping.cumulativePacketLoss(-1))
    }

    @Test
    fun previewSizeRejectsUnsetDefinition() {
        assertEquals(640 to 480, LinphoneStatsMapping.previewSize(640, 480))
        assertNull(LinphoneStatsMapping.previewSize(0, 480))
        assertNull(LinphoneStatsMapping.previewSize(640, 0))
        assertNull(LinphoneStatsMapping.previewSize(-2, -2))
    }

    @Test
    fun videoStatsLineShowsNoNewFrameDespiteStaleRate() {
        assertEquals(
            "Video stats: codec=VP8 new_frame=no decoder_fps=15.0 capture_fps=14.9 received=unknown " +
                "sent=640x480 decoder=a encoder=b",
            LinphoneStatsMapping.videoStatsLine("VP8", false, 15f, 14.94f, null, 640 to 480, "a", "b"),
        )
    }

    @Test
    fun ratingIsAbsentUntilTheEngineHasOne() {
        assertNull(LinphoneStatsMapping.rating(-1f))
        assertNull(LinphoneStatsMapping.rating(null))
        assertEquals(0f, LinphoneStatsMapping.rating(0f))
        assertEquals(4.5f, LinphoneStatsMapping.rating(4.5f))
    }

    @Test
    fun onlyH26xMapsToMediaCodec() {
        assertEquals("video/avc", LinphoneStatsMapping.mediaCodecMime("h264"))
        assertEquals("video/hevc", LinphoneStatsMapping.mediaCodecMime("H265"))
        assertNull(LinphoneStatsMapping.mediaCodecMime("VP8"))
        assertNull(LinphoneStatsMapping.mediaCodecMime("AV1"))
    }
}
