package org.evensteven.phone.simcap

import kotlin.math.abs
import kotlin.math.sqrt

object PcmUtil {
    const val ASR_RATE = 16000

    fun rms(s: ShortArray, n: Int = s.size): Double {
        if (n == 0) return 0.0
        var acc = 0.0
        for (i in 0 until n) acc += s[i].toDouble() * s[i]
        return sqrt(acc / n)
    }

    fun isDigitalSilence(s: ShortArray, n: Int = s.size): Boolean {
        for (i in 0 until n) if (s[i].toInt() != 0) return false
        return true
    }

    /** Stereo interleaved to mono by averaging. */
    fun downmix(stereo: ShortArray): ShortArray =
        ShortArray(stereo.size / 2) { ((stereo[2 * it] + stereo[2 * it + 1]) / 2).toShort() }

    /**
     * Streaming linear resampler (any in-rate to out-rate); keeps phase across
     * chunks. Linear interpolation with a box pre-average when decimating is
     * adequate for 8-24 kHz speech; not for music.
     */
    class Resampler(private val inRate: Int, private val outRate: Int = ASR_RATE) {
        private var pos = 0.0          // position in input units of the next output sample
        private var carry = ShortArray(0)

        fun process(input: ShortArray): ShortArray {
            if (inRate == outRate) return input.copyOf()
            val data = carry + input
            val step = inRate.toDouble() / outRate
            val out = ArrayList<Short>((data.size / step).toInt() + 1)
            val box = maxOf(1, step.toInt())
            while (pos + box + 1 < data.size) {
                val i = pos.toInt()
                val f = pos - i
                // average `box` input samples around the interpolation point to lowpass when decimating
                var a = 0.0; var b = 0.0
                for (k in 0 until box) { a += data[i + k]; b += data[i + k + 1] }
                a /= box; b /= box
                out += (a + (b - a) * f).toInt().coerceIn(-32768, 32767).toShort()
                pos += step
            }
            val consumed = pos.toInt().coerceAtMost(data.size)
            carry = data.copyOfRange(consumed, data.size)
            pos -= consumed
            return out.toShortArray()
        }
    }

    fun peak(s: ShortArray): Int = s.maxOfOrNull { abs(it.toInt()) } ?: 0
}
