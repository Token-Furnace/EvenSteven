package org.evensteven.phone.service

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Shared PCM16 level math (#834): one implementation for the Moonshine energy
 * gate and the engine-agnostic caption health detector.
 *
 * dBFS is referenced to 32768: a full-scale square wave reads 0 dBFS, a
 * full-scale sine -3 dBFS. An all-zero buffer is -inf, floored by the epsilon
 * to a very negative finite number.
 */
object AudioLevel {

    /** RMS of 16-bit PCM in dBFS referenced to 32768. */
    fun rmsDbfs(pcm16: ShortArray, offset: Int = 0, count: Int = pcm16.size - offset): Double {
        if (count <= 0) return Double.NEGATIVE_INFINITY
        var sum = 0.0
        val end = offset + count
        for (i in offset until end) {
            val s = pcm16[i].toDouble()
            sum += s * s
        }
        val rms = sqrt(sum / count)
        return 20.0 * log10(rms / 32768.0 + 1e-12)
    }
}
