package org.evensteven.phone.sip

import android.media.MediaCodecList
import android.os.Build

/**
 * #834: names the codec component Android would pick for a video codec, the
 * first one listed for its MIME type (what `MediaCodec.create*ByType` uses).
 * The pinned SDK does not report the component it opened, so this is the
 * platform default, not an observation of the running codec.
 */
internal object VideoCodecComponent {
    private val cache = HashMap<Pair<String, Boolean>, String>()

    fun describe(codec: String, encoder: Boolean): String {
        // Linphone runs VP8 and AV1 on its own CPU libraries.
        val mime = LinphoneStatsMapping.mediaCodecMime(codec) ?: return "not_mediacodec"
        return cache.getOrPut(mime to encoder) {
            runCatching {
                val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first { info ->
                    info.isEncoder == encoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                }
                val kind = when {
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> "hw_unknown"
                    info.isHardwareAccelerated -> "hw"
                    else -> "sw"
                }
                "${info.name}($kind,android_default)"
            }.getOrDefault("unknown")
        }
    }
}
