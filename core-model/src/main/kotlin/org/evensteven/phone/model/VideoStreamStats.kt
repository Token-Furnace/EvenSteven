package org.evensteven.phone.model

import java.util.Locale

/** Whether new pictures keep coming out of the decoder (#819). */
data class VideoFlow(
    /** Frames the probe saw. It samples, so this is less than all decoded frames. */
    val framesSeen: Long,
    /** How long the probe has been waiting for the next frame; 0 when it is not waiting. */
    val waitingMs: Long,
    val freezeCount: Int,
    val frozenMs: Long,
    val longestFreezeMs: Long,
)

/**
 * Figures of the video stream of one call, read locally from the engine. Null
 * means that the engine did not report the value. No address, name or picture.
 */
data class VideoStreamStats(
    val packetsReceived: Long,
    val packetsSent: Long,
    val downloadKbps: Float,
    val uploadKbps: Float,
    /** What this phone misses. */
    val lossRxPercent: Float,
    /** What the other side reports that it misses. */
    val lossTxPercent: Float,
    val jitterMs: Float,
    val receivedFps: Float? = null,
    val captureFps: Float? = null,
    val receivedSize: Pair<Int, Int>? = null,
    val sentSize: Pair<Int, Int>? = null,
    /** Null while no picture is expected on this phone, or the other side has not agreed to video yet. */
    val flow: VideoFlow? = null,

    /**
     * ms since engine last observed a far-end RTCP report for this stream
     * (observation-based); null = none observed yet on this call; when null or
     * stale the far-end sending-loss figure is unknown, never a measured 0.
     * No address/identity.
     */
    val farReportAgeMs: Long? = null,
)

/** A far-end RTCP report older than this is stale: its sending-loss figure is unknown (#819). */
const val FAR_REPORT_STALE_MS: Long = 15_000L

/**
 * One periodic log line with the quality of audio and video. Rates and counts
 * only. [SipCallStatsSnapshot.remotePeer] and the Call-ID are left out on purpose.
 *
 * Far-end sending loss (`*_loss_tx`) is only a measurement while a far-end RTCP
 * report block was observed recently. RFC 3550 §6.4.2: "The fraction of RTP data packets from source SSRC_n lost since the previous SR or RR packet was sent ... If the loss is negative due to duplicates, the fraction lost is set to zero. Note that a receiver cannot tell whether any packets were lost after the last one received, and that there will be no reception report block issued for a source if all packets from that source sent during the last reporting interval have been lost." No/stale report block ⇒ no measurement ⇒ unknown, never 0.
 */
fun SipCallStatsSnapshot.qualityLine(): String = buildString {
    fun one(value: Float?) = value?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "unknown"
    fun farLoss(value: Float?, age: Long?) =
        if (age == null || age > FAR_REPORT_STALE_MS) "unknown" else one(value)
    append("sip_call_quality engine_rating=").append(one(engineRating))
    append(" audio=").append(audioCodec)
    append(" a_loss_rx=").append(one(lossRateRxPercent))
    append(" a_loss_tx=").append(farLoss(lossRateTxPercent, farReportAgeMs))
    append(" a_far_age_ms=").append(farReportAgeMs?.toString() ?: "unknown")
    append(" a_late=").append(one(lateRatePercent))
    append(" mic_silenced=").append(micSilenced ?: "unknown")
    append(" a_jitter_ms=").append(one(jitterMs))
    append(" rtt_ms=").append(one(roundTripMs))
    append(" a_kbps=").append(one(downloadKbps)).append('/').append(one(uploadKbps))
    val video = videoStream ?: return@buildString
    append(" video=").append(videoCodec.ifBlank { "unknown" })
    append(" v_loss_rx=").append(one(video.lossRxPercent))
    append(" v_loss_tx=").append(farLoss(video.lossTxPercent, video.farReportAgeMs))
    append(" v_far_age_ms=").append(video.farReportAgeMs?.toString() ?: "unknown")
    append(" v_jitter_ms=").append(one(video.jitterMs))
    append(" v_kbps=").append(one(video.downloadKbps)).append('/').append(one(video.uploadKbps))
    append(" v_fps=").append(one(video.receivedFps)).append('/').append(one(video.captureFps))
    append(" v_size=").append(video.receivedSize?.let { "${it.first}x${it.second}" } ?: "unknown")
    val flow = video.flow ?: return@buildString
    append(" freezes=").append(flow.freezeCount)
    append(" frozen_ms=").append(flow.frozenMs)
    append(" longest_ms=").append(flow.longestFreezeMs)
}
