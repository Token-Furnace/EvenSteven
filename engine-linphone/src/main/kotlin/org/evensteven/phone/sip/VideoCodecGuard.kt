package org.evensteven.phone.sip

import android.annotation.SuppressLint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.SystemClock
import java.util.ServiceLoader

/**
 * #834: makes Linphone open its codecs by the name we choose. Implemented by
 * the app over JNI (this module never loads native code) and found through
 * [ServiceLoader]. It must be installed before the Linphone SDK is loaded.
 */
interface VideoCodecOpener {
    /** Called on Linphone's media threads. */
    interface Policy {
        /** Component to open, or null to refuse. */
        fun pick(mime: String, encoder: Boolean): String?

        /** The codec that was really opened, or null when that failed. */
        fun onOpened(encoder: Boolean, codec: MediaCodec?)

        fun onEvent(encoder: Boolean, event: VideoCodecEvent)
    }

    /** False when the native part did not load; video then stays off. */
    fun install(policy: Policy): Boolean
}

/** What happened to an open codec. The order is known to codec_guard.c. */
enum class VideoCodecEvent {
    /** Refused its configuration or its start. */
    FAILED,
    STARTED,

    /** Broke while running, for example because Android took it away. */
    LOST,

    /** First output since the last start or loss. */
    PRODUCED,
}

interface VideoCodecOpenerFactory {
    fun create(): VideoCodecOpener
}

/**
 * #834: probes the phone's codecs, chooses the components Linphone opens and
 * remembers which ones it really opened. See [HardwareVideoPolicy].
 */
internal class VideoCodecGuard(
    private val debugBuild: Boolean,
    private val width: Int,
    private val height: Int,
    private val log: (String) -> Unit,
) : VideoCodecOpener.Policy {

    private val components: List<VideoComponent> by lazy { probe() }
    @Volatile private var encoder: OpenedVideoCodec? = null
    @Volatile private var decoder: OpenedVideoCodec? = null

    val installed: Boolean = runCatching {
        ServiceLoader.load(VideoCodecOpenerFactory::class.java).firstOrNull()?.create()?.install(this)
    }.getOrNull() == true

    /** Codecs to offer, best first; empty means audio only. */
    fun offer(): List<String> {
        val allowed = labSoftwareCodecs()
        // Without the native part the component cannot be chosen or seen.
        return if (installed || allowed.isNotEmpty()) HardwareVideoPolicy.offer(components, allowed) else emptyList()
    }

    /** One line for the start-up log. */
    fun summary(): String =
        "by_name=$installed " + components.joinToString(" ") {
            "${it.name}(${if (it.encoder) "enc" else "dec"},${if (it.hardware) "hw" else "sw"})"
        }

    /** [codec] is the SDP name in use; an unused direction is not judged. */
    fun verdict(codec: String, runningMs: Long, sends: Boolean, receives: Boolean) = HardwareVideoPolicy.verdict(
        encoder.takeIf { sends }, decoder.takeIf { receives }, runningMs, SystemClock.elapsedRealtime(), codec.uppercase() in labSoftwareCodecs(),
    )

    fun forget() {
        encoder = null
        decoder = null
    }

    /** For the video stats line: the component that was opened. */
    fun describe(encoder: Boolean): String {
        val codec = (if (encoder) this.encoder else decoder) ?: return "not_observed"
        val kind = if (codec.hardware) "hw" else "sw"
        return "${codec.name ?: "none"}($kind${if (codec.failedAtMs != null) ",failed" else ""})"
    }

    override fun pick(mime: String, encoder: Boolean): String? =
        HardwareVideoPolicy.pick(components, mime, encoder, labSoftwareCodecs())

    override fun onOpened(encoder: Boolean, codec: MediaCodec?) {
        // Read back from the codec itself, not from what pick() asked for.
        val name = codec?.let { runCatching { it.name }.getOrNull() }
        val hardware = codec != null && runCatching { isHardware(codec.codecInfo) }.getOrDefault(false)
        // Keep the time of the first failure until the codec works again:
        // retries must not extend the grace.
        val before = if (encoder) this.encoder else decoder
        val failedAt = before?.failedAtMs ?: if (codec == null) SystemClock.elapsedRealtime() else null
        val opened = OpenedVideoCodec(name, hardware, failedAt, lost = before?.lost == true)
        if (encoder) this.encoder = opened else decoder = opened
        log("Video codec opened: ${if (encoder) "encoder" else "decoder"}=${describe(encoder)}")
    }

    override fun onEvent(encoder: Boolean, event: VideoCodecEvent) {
        val current = (if (encoder) this.encoder else decoder) ?: return
        val next = HardwareVideoPolicy.after(current, event, SystemClock.elapsedRealtime())
        if (next == current) return
        if (encoder) this.encoder = next else decoder = next
        log("Video codec ${event.name.lowercase()}: ${describe(encoder)}")
    }

    private fun probe(): List<VideoComponent> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.flatMap { info ->
            HardwareVideoPolicy.PREFERENCE.mapNotNull { codec ->
                val mime = LinphoneStatsMapping.mediaCodecMime(codec) ?: return@mapNotNull null
                val type = info.supportedTypes.firstOrNull { it.equals(mime, ignoreCase = true) }
                    ?: return@mapNotNull null
                val video = info.getCapabilitiesForType(type).videoCapabilities ?: return@mapNotNull null
                // A call can be upright or sideways.
                if (!video.isSizeSupported(width, height) && !video.isSizeSupported(height, width)) {
                    return@mapNotNull null
                }
                VideoComponent(info.name, mime, info.isEncoder, isHardware(info))
            }
        }
    }.getOrElse {
        log("Video codec probe failed: ${it.javaClass.simpleName}")
        emptyList()
    }

    private fun isHardware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            HardwareVideoPolicy.isHardware(
                info.name, info.canonicalName, info.isHardwareAccelerated, info.isSoftwareOnly,
            )
        } else {
            HardwareVideoPolicy.isHardware(info.name, info.name, null, null)
        }

    /**
     * Lab only: emulators have no hardware encoder. In debug builds
     * `setprop debug.evensteven.video.allow_sw h265,h264` lets the named codecs
     * run in software. It is read every time, so a test can withdraw it in a call.
     */
    @SuppressLint("PrivateApi")
    private fun labSoftwareCodecs(): Set<String> {
        if (!debugBuild) return emptySet()
        val value = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, LAB_SOFTWARE_PROPERTY) as String
        }.getOrDefault("")
        return value.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
    }

    private companion object {
        const val LAB_SOFTWARE_PROPERTY = "debug.evensteven.video.allow_sw"
    }
}
