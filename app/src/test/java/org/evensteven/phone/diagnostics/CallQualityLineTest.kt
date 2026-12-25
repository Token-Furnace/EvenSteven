package org.evensteven.phone.diagnostics

import org.evensteven.phone.model.FAR_REPORT_STALE_MS
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.VideoFlow
import org.evensteven.phone.model.VideoStreamStats
import org.evensteven.phone.model.qualityLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallQualityLineTest {
    private val audioOnly = SipCallStatsSnapshot(
        remotePeer = "sip:5550100@pbx.example.net",
        sipCallId = "abc123@10.0.0.7",
        audioCodec = "opus",
        audioSampleRateHz = 48000,
        videoCodec = "",
        encryption = "SRTP",
        downloadKbps = 40f,
        uploadKbps = 41.5f,
        packetsRecv = 10,
        packetsSent = 11,
        bytesRecv = 12,
        bytesSent = 13,
        lossRateRxPercent = 1.25f,
        lossRateTxPercent = 0f,
        discardedPackets = 0,
        jitterMs = 20f,
        roundTripMs = 30f,
        engineRating = 4.2f,
    )

    @Test
    fun `audio call`() {
        assertEquals(
            "sip_call_quality engine_rating=4.2 audio=opus a_loss_rx=1.3 a_loss_tx=unknown " +
                "a_far_age_ms=unknown a_late=unknown mic_silenced=unknown a_jitter_ms=20.0 rtt_ms=30.0 a_kbps=40.0/41.5",
            audioOnly.qualityLine(),
        )
    }

    @Test
    fun `video call adds the picture figures and never an address`() {
        val line = audioOnly.copy(
            videoCodec = "H264",
            videoStream = VideoStreamStats(
                500, 400, 300f, 200f, 2f, 0f, 5f, 14.9f, 15f, 640 to 480, 640 to 480,
                VideoFlow(100, 0, 2, 3_700, 3_000),
            ),
        ).qualityLine()
        assertEquals(
            " video=H264 v_loss_rx=2.0 v_loss_tx=unknown v_far_age_ms=unknown v_jitter_ms=5.0 v_kbps=300.0/200.0 v_fps=14.9/15.0 " +
                "v_size=640x480 freezes=2 frozen_ms=3700 longest_ms=3000",
            line.removePrefix(audioOnly.qualityLine()),
        )
        listOf("5550100", "example", "abc123", "10.0.0.7").forEach { assertFalse(line.contains(it)) }
    }

    @Test
    fun `fresh far report makes the audio sending loss numeric and carries its age`() {
        assertEquals(
            "sip_call_quality engine_rating=4.2 audio=opus a_loss_rx=1.3 a_loss_tx=0.0 " +
                "a_far_age_ms=500 a_late=unknown mic_silenced=unknown a_jitter_ms=20.0 rtt_ms=30.0 a_kbps=40.0/41.5",
            audioOnly.copy(farReportAgeMs = 500).qualityLine(),
        )
    }

    @Test
    fun `far report age at the stale boundary still measures`() {
        assertEquals(
            "sip_call_quality engine_rating=4.2 audio=opus a_loss_rx=1.3 a_loss_tx=0.0 " +
                "a_far_age_ms=15000 a_late=unknown mic_silenced=unknown a_jitter_ms=20.0 rtt_ms=30.0 a_kbps=40.0/41.5",
            audioOnly.copy(farReportAgeMs = FAR_REPORT_STALE_MS).qualityLine(),
        )
    }

    @Test
    fun `one ms past the stale boundary the audio sending loss is unknown`() {
        assertEquals(
            "sip_call_quality engine_rating=4.2 audio=opus a_loss_rx=1.3 a_loss_tx=unknown " +
                "a_far_age_ms=15001 a_late=unknown mic_silenced=unknown a_jitter_ms=20.0 rtt_ms=30.0 a_kbps=40.0/41.5",
            audioOnly.copy(farReportAgeMs = FAR_REPORT_STALE_MS + 1).qualityLine(),
        )
    }

    @Test
    fun `video mirrors the far report age freshness for its sending loss`() {
        val fresh = audioOnly.copy(
            videoCodec = "H264",
            videoStream = VideoStreamStats(
                500, 400, 300f, 200f, 2f, 0f, 5f, 14.9f, 15f, 640 to 480, 640 to 480,
                VideoFlow(100, 0, 2, 3_700, 3_000), farReportAgeMs = 500,
            ),
        ).qualityLine()
        assertTrue(fresh.contains(" v_loss_tx=0.0 v_far_age_ms=500 "))

        val stale = audioOnly.copy(
            videoCodec = "H264",
            videoStream = VideoStreamStats(
                500, 400, 300f, 200f, 2f, 0f, 5f, 14.9f, 15f, 640 to 480, 640 to 480,
                VideoFlow(100, 0, 2, 3_700, 3_000), farReportAgeMs = FAR_REPORT_STALE_MS + 1,
            ),
        ).qualityLine()
        assertTrue(stale.contains(" v_loss_tx=unknown v_far_age_ms=15001 "))
        listOf("5550100", "example", "abc123", "10.0.0.7").forEach { assertFalse(stale.contains(it)) }
    }
}
