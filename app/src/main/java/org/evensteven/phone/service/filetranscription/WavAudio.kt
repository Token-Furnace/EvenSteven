package org.evensteven.phone.service.filetranscription

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.evensteven.phone.service.AudioLevel
import org.evensteven.phone.service.CaptionHealthDetector

/** A 16-bit PCM WAV file as one channel; more channels are averaged. */
internal class WavAudio(val samples: ShortArray, val rateHz: Int) {

    /** True when any tenth of a second is loud enough to be speech. */
    fun hasSound(): Boolean {
        val window = maxOf(1, rateHz / 10)
        return (samples.indices step window).any { start ->
            AudioLevel.rmsDbfs(samples.copyOfRange(start, minOf(start + window, samples.size))) >=
                CaptionHealthDetector.OPEN_DBFS
        }
    }

    companion object {
        private const val PCM = 1
        private const val EXTENSIBLE = 0xFFFE

        /** Null for anything else: missing, not RIFF/WAVE, not 16-bit PCM, or too long. */
        fun read(file: File): WavAudio? = try {
            val limit = FileTranscript.MAX_SECONDS * 48_000L * 4 + 4_096
            if (!file.isFile || file.length() > limit) null else parse(file.readBytes())
        } catch (_: IOException) {
            null
        }

        /**
         * RIFF: a 12-byte "RIFF size WAVE" header, then chunks of 4-byte id,
         * 4-byte little-endian length and data padded to an even length.
         */
        fun parse(bytes: ByteArray): WavAudio? {
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            fun id(at: Int) = String(bytes, at, 4, Charsets.US_ASCII)
            if (bytes.size < 12 || id(0) != "RIFF" || id(8) != "WAVE") return null
            var at = 12
            var channels = 0
            var rate = 0
            while (at + 8 <= bytes.size) {
                val length = data.getInt(at + 4)
                if (length < 0) return null
                val start = at + 8
                // A recorder that was cut off leaves a length past the end.
                val present = minOf(length, bytes.size - start)
                if (id(at) == "fmt " && present >= 16) {
                    val format = data.getShort(start).toInt() and 0xFFFF
                    channels = data.getShort(start + 2).toInt()
                    rate = data.getInt(start + 4)
                    val bits = data.getShort(start + 14).toInt()
                    if ((format != PCM && format != EXTENSIBLE) || bits != 16) return null
                } else if (id(at) == "data") {
                    if (channels !in 1..8 || rate !in 8_000..48_000) return null
                    val frames = present / (2 * channels)
                    if (frames > rate.toLong() * FileTranscript.MAX_SECONDS) return null
                    val samples = ShortArray(frames) { frame ->
                        var sum = 0
                        for (channel in 0 until channels) sum += data.getShort(start + 2 * (frame * channels + channel))
                        (sum / channels).toShort()
                    }
                    return WavAudio(samples, rate)
                }
                if (length > bytes.size) return null
                at = start + length + (length and 1)
            }
            return null
        }
    }
}
