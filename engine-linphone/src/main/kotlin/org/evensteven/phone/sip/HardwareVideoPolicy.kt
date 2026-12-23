package org.evensteven.phone.sip

/** One MediaCodecList entry for one MIME type. */
internal data class VideoComponent(
    val name: String,
    val mime: String,
    val encoder: Boolean,
    val hardware: Boolean,
)

/** What is known about the codec Linphone opened for one direction. */
internal data class OpenedVideoCodec(
    val name: String?,
    val hardware: Boolean,
    /** When it first failed; null while it works. */
    val failedAtMs: Long? = null,
    /** Broke in the middle of a call: only new output proves that it works. */
    val lost: Boolean = false,
)

/**
 * #834 owner rule: H.265 when both ends have it, else H.264, and video never
 * runs on the CPU on our side. Pure decisions; [VideoCodecGuard] feeds them.
 */
internal object HardwareVideoPolicy {
    /**
     * SDP names in order of preference. RFC 3264 section 5.1: "the formats
     * MUST be listed in order of preference". VP8, AV1 and H.263 are software
     * in Linphone and therefore missing on purpose. H.265 is left for #834.
     */
    val PREFERENCE = listOf("H264")

    /** Linphone retries a failed codec by itself; give that this long. */
    const val RECOVERY_GRACE_MS = 3_000L

    /** Video running this long without any observed codec cannot be verified. */
    const val UNOBSERVED_LIMIT_MS = 10_000L

    enum class Verdict { OK, FAILED }

    /**
     * [accelerated] and [softwareOnly] are null before Android 10. The vendor
     * sets the flags and Android cannot test them, so the name must agree too.
     */
    fun isHardware(name: String, canonicalName: String, accelerated: Boolean?, softwareOnly: Boolean?): Boolean =
        accelerated != false && softwareOnly != true &&
            listOf(name, canonicalName).none { raw ->
                val n = raw.lowercase()
                SOFTWARE_PREFIXES.any { n.startsWith(it) } || SOFTWARE_MARKS.any { it in n } || n.endsWith(".sw")
            } &&
            // Before Android 10 only the name tells: an unknown vendor is in doubt, so no.
            (accelerated != null || HARDWARE_PREFIXES.any { name.lowercase().startsWith(it) })

    /** Component to open, or null. [allowSoftware] is the lab override (SDP names). */
    fun pick(all: List<VideoComponent>, mime: String, encoder: Boolean, allowSoftware: Set<String>): String? {
        val fitting = all.filter { it.encoder == encoder && it.mime.equals(mime, ignoreCase = true) }
        val softwareAllowed = allowSoftware.any { LinphoneStatsMapping.mediaCodecMime(it).equals(mime, true) }
        return (fitting.firstOrNull { it.hardware } ?: fitting.firstOrNull().takeIf { softwareAllowed })?.name
    }

    /** Codecs to offer, best first: only those we can both encode and decode. */
    fun offer(all: List<VideoComponent>, allowSoftware: Set<String>): List<String> =
        PREFERENCE.filter { codec ->
            val mime = LinphoneStatsMapping.mediaCodecMime(codec) ?: return@filter false
            pick(all, mime, encoder = true, allowSoftware) != null &&
                pick(all, mime, encoder = false, allowSoftware) != null
        }

    fun after(codec: OpenedVideoCodec, event: VideoCodecEvent, nowMs: Long): OpenedVideoCodec = when (event) {
        VideoCodecEvent.FAILED -> codec.copy(failedAtMs = codec.failedAtMs ?: nowMs)
        VideoCodecEvent.LOST -> codec.copy(failedAtMs = codec.failedAtMs ?: nowMs, lost = true)
        // A restarted codec can run and still show nothing.
        VideoCodecEvent.STARTED -> if (codec.lost) codec else codec.copy(failedAtMs = null)
        VideoCodecEvent.PRODUCED -> codec.copy(failedAtMs = null, lost = false)
    }

    /**
     * True when the call still uses the codec it should have left. RFC 3261
     * section 14.1: after a refused re-INVITE "the session parameters MUST
     * remain unchanged, as if no re-INVITE had been issued".
     */
    fun stepRefused(used: String, steppedDown: Boolean, runningMs: Long): Boolean =
        steppedDown && runningMs >= RECOVERY_GRACE_MS && used.uppercase() in PREFERENCE.dropLast(1)

    /** Codec to renegotiate to after [failed] stopped working; null means audio only. */
    fun fallback(failed: String, offer: List<String>, alreadySteppedDown: Boolean): String? {
        val index = PREFERENCE.indexOf(failed.uppercase())
        if (alreadySteppedDown || index < 0) return null
        return PREFERENCE.drop(index + 1).firstOrNull { it in offer }
    }

    /** [softwareAllowed]: the lab override covers the codec in use. */
    fun verdict(
        encoder: OpenedVideoCodec?,
        decoder: OpenedVideoCodec?,
        runningMs: Long,
        nowMs: Long,
        softwareAllowed: Boolean,
    ): Verdict {
        val seen = listOfNotNull(encoder, decoder)
        val broken = seen.any { it.failedAtMs != null && nowMs - it.failedAtMs >= RECOVERY_GRACE_MS }
        val software = seen.any { it.name != null && !it.hardware }
        val unobserved = seen.isEmpty() && runningMs >= UNOBSERVED_LIMIT_MS
        return if (broken || (!softwareAllowed && (software || unobserved))) Verdict.FAILED else Verdict.OK
    }

    private val SOFTWARE_MARKS = listOf(".sw.", ".sw-", "swvdec", "swvenc", "sw.dec", "sw.enc")

    private val HARDWARE_PREFIXES = listOf(
        "omx.qcom.", "c2.qti.", "omx.exynos.", "c2.exynos.", "omx.mtk.", "c2.mtk.", "omx.sec.",
        "omx.hisi.", "omx.nvidia.", "omx.intel.", "omx.amlogic.", "omx.rk.",
    )

    private val SOFTWARE_PREFIXES =
        listOf("omx.google.", "c2.android.", "c2.google.", "omx.ffmpeg.", "c2.ffmpeg.")
}
