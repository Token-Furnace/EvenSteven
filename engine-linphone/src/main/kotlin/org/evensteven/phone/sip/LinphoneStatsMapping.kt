package org.evensteven.phone.sip

import java.util.Locale

/**
 * Issue #489: pure, SDK-free mapping helpers for the debug event-stream
 * extensions of [org.evensteven.phone.model.SipCallStatsSnapshot].
 *
 * Everything here takes primitives or already-extracted SDK values so it is
 * unit-testable on the JVM without liblinphone. [LinphoneEngine.getCallStats]
 * is the only caller; it stays a thin extraction layer over these functions.
 *
 * Availability contract: a null result means "the pinned engine cannot
 * report this", never a zero-filled guess. Only values that javap confirms in
 * the pinned Linphone SDK 5.4.129 (`CallParams.getVideoDirection()`,
 * `CallStats.getRtpCumPacketLoss()`, `Call.videoStats`,
 * `Core.currentPreviewVideoDefinition()`, `Core.getVideoDevice()`) are read.
 */
internal object LinphoneStatsMapping {

    /**
     * `MediaDirection` enum name -> stable upper-snake token understood by the
     * event stream. `Invalid` and unknown names are withheld (null) rather
     * than echoed as if negotiated.
     */
    fun directionToken(enumName: String?): String? =
        when (enumName?.trim()?.lowercase()) {
            "sendrecv" -> "SEND_RECV"
            "sendonly" -> "SEND_ONLY"
            "recvonly" -> "RECV_ONLY"
            "inactive" -> "INACTIVE"
            else -> null // null, blank, "invalid", or a future unknown value.
        }

    /**
     * Camera facing from the active Linphone video-device name. Uses exactly
     * the evidence the existing front-camera preference already trusts
     * ("front" / "facing=1" in [LinphoneEngine.selectPreferredFrontCamera]).
     *
     * Returns null when there is no device name at all, and `unknown` when a
     * device exists but its name carries no facing hint - the two are
     * different facts and must not collapse into one.
     */
    fun cameraFacing(deviceName: String?): String? {
        val name = deviceName?.trim().orEmpty()
        if (name.isEmpty()) return null
        val lower = name.lowercase()
        return when {
            lower.contains("front") || lower.contains("facing=1") -> "front"
            lower.contains("back") || lower.contains("rear") || lower.contains("facing=0") -> "back"
            else -> "unknown"
        }
    }

    /**
     * Aggregate media bitrate in kbit/s: every reported direction summed.
     * Null only when no stream reported anything; a reported 0 stays 0 (it is
     * a real measurement, not an absence). Negative values are clamped away.
     */
    fun aggregateBitrateKbps(
        audioDownloadKbps: Float?,
        audioUploadKbps: Float?,
        videoDownloadKbps: Float?,
        videoUploadKbps: Float?,
    ): Float? {
        if (audioDownloadKbps == null && audioUploadKbps == null &&
            videoDownloadKbps == null && videoUploadKbps == null
        ) {
            return null
        }
        return (audioDownloadKbps ?: 0f).coerceAtLeast(0f) +
            (audioUploadKbps ?: 0f).coerceAtLeast(0f) +
            (videoDownloadKbps ?: 0f).coerceAtLeast(0f) +
            (videoUploadKbps ?: 0f).coerceAtLeast(0f)
    }

    /**
     * Cumulative RTP loss count, summed across the streams that reported one.
     * Null only when neither stream has a stats object; a stream reporting a
     * real 0 contributes 0.
     */
    fun cumulativePacketLoss(audio: Int?, video: Int?): Int? {
        if (audio == null && video == null) return null
        return (audio ?: 0).coerceAtLeast(0) + (video ?: 0).coerceAtLeast(0)
    }

    /**
     * Valid preview definition, or null. The pinned Linphone SDK returns an
     * unset video definition as 0x0, which must not be published as a real
     * capture size.
     */
    fun previewSize(width: Int, height: Int): Pair<Int, Int>? =
        if (width > 0 && height > 0) width to height else null

    /** Linphone's 0 to 5 rating; it returns -1 while it has none. */
    fun rating(raw: Float?): Float? = raw?.takeIf { it in 0f..5f }

    /** SDP codec name -> Android MIME type, only for codecs Linphone runs on MediaCodec. */
    fun mediaCodecMime(codec: String): String? =
        when (codec.uppercase(Locale.ROOT)) {
            "H264" -> "video/avc"
            "H265" -> "video/hevc"
            else -> null
        }

    /**
     * #834: one periodic video line. Carries no peer, address or call identifier.
     * `new_frame` says whether anything decoded since the previous line. The two
     * rates are the SDK's averages: the decoder one can read high or go stale,
     * and the other is measured at the camera, not after encoding or sending.
     */
    fun videoStatsLine(
        codec: String,
        newFrame: Boolean?,
        receivedFps: Float,
        captureFps: Float,
        receivedSize: Pair<Int, Int>?,
        sentSize: Pair<Int, Int>?,
        decoder: String,
        encoder: String,
    ): String {
        fun fps(value: Float) = String.format(Locale.ROOT, "%.1f", value.coerceAtLeast(0f))
        fun size(value: Pair<Int, Int>?) = value?.let { "${it.first}x${it.second}" } ?: "unknown"
        return "Video stats: codec=${codec.ifBlank { "unknown" }} " +
            "new_frame=${newFrame?.let { if (it) "yes" else "no" } ?: "unknown"} " +
            "decoder_fps=${fps(receivedFps)} capture_fps=${fps(captureFps)} " +
            "received=${size(receivedSize)} sent=${size(sentSize)} " +
            "decoder=$decoder encoder=$encoder"
    }
}

/**
 * Observation-based age of the far-end RTCP report for one media stream (#819).
 *
 * Why observation-based: neither pinned Linphone SDK exposes an RTCP timestamp
 * or report count on `CallStats` (javap-verified absence in 5.4.129 and 5.5.52),
 * so the closest public evidence is what a far-end report block leaves behind:
 * the oRTP RTCP receive-bandwidth sliding window
 * (`CallStats.rtcpDownloadBandwidth > 0` = an RTCP report arrived recently) and
 * a change of the report-carried figures (`CallStats.receiverLossRate`,
 * `CallStats.roundTripDelay`) between two polls.
 *
 * Fresh evidence = [freshEvidence] true OR the tuple changed since the previous
 * poll; either stamps the observation time, so the returned age restarts at 0.
 * The tuple-change half catches reports the bandwidth window misses (and vice
 * versa), but a peer whose reports are byte-identical for a long time reads as
 * stale - that is the honest answer, not a fabricated 0.
 *
 * Resolution bound: [LinphoneEngine.getCallStats] polls at the media-health
 * sample cadence (MediaHealthMonitor.SAMPLE_INTERVAL_MS = 1000 ms), so ages are
 * quantized to the poll grid and a report that arrived between polls lands on
 * the next poll.
 *
 * Fail-safe direction: a missed change detection only makes the age older, and
 * an older age eventually crosses the caller's stale threshold - unknown, never
 * a false measured 0 sending loss.
 */
class FarReportAgeTracker(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private class Seen(var tuple: List<Float>, var changedAtMs: Long = Long.MIN_VALUE)

    private val seen = object : LinkedHashMap<String, Seen>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Seen>?,
        ): Boolean = size > MAX_TRACKED_CALLS
    }

    /**
     * Observe one poll of stream [id]. [freshEvidence] says the engine just saw
     * RTCP from the far end; [tuple] is the report-carried figure set to compare
     * with the previous poll. Returns the age in ms since the far-end report
     * was last observed, or null when none has been observed yet on this call.
     */
    @Synchronized
    fun observe(id: String, freshEvidence: Boolean, tuple: List<Float>): Long? {
        val now = nowMs()
        val previous = seen[id]
        if (previous == null) {
            // First sample for this call: nothing observed yet stamps nothing,
            // fresh evidence stamps now (age 0, the report just arrived).
            val changedAt = if (freshEvidence) now else Long.MIN_VALUE
            seen[id] = Seen(tuple, changedAt)
            return if (changedAt == Long.MIN_VALUE) null else (now - changedAt).coerceAtLeast(0)
        }
        if (freshEvidence || previous.tuple != tuple) {
            if (previous.tuple != tuple) previous.tuple = tuple
            previous.changedAtMs = now
        }
        return if (previous.changedAtMs == Long.MIN_VALUE) {
            null
        } else {
            (now - previous.changedAtMs).coerceAtLeast(0)
        }
    }

    /** Drop [id]'s observation state (call ended); a later call starts unknown again. */
    @Synchronized
    fun forget(id: String) {
        seen.remove(id)
    }

    companion object {
        /** A port can outlive many calls; bounded LRU keeps it honest. */
        const val MAX_TRACKED_CALLS: Int = 64
    }
}
