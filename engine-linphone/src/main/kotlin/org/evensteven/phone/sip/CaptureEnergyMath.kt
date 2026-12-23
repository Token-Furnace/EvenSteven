package org.evensteven.phone.sip

import kotlin.math.abs
import kotlin.math.log10

/**
 * Integer energy maths of the #831 D5 capture probe, kept free of Android
 * types so it runs as a plain JVM unit test.
 *
 * Privacy: only aggregate integers leave this object - never a sample, a
 * timestamped buffer or anything that could reconstruct audio.
 */
internal object CaptureEnergyMath {

    /** Floor of the reported peak: digital silence is exactly [FLOOR_DBFS]. */
    const val FLOOR_DBFS: Int = -96

    /**
     * Rounded peak of the first [count] samples in dBFS (0 dBFS = full
     * scale). All-zero (or empty) input returns [FLOOR_DBFS], never -Infinity.
     */
    fun peakDbfs(samples: ShortArray, count: Int): Int {
        val n = count.coerceIn(0, samples.size)
        var peak = 0
        for (i in 0 until n) {
            val v = abs(samples[i].toInt())
            if (v > peak) peak = v
        }
        if (peak == 0) return FLOOR_DBFS
        val db = 20.0 * log10(peak / 32768.0)
        return db.toInt().coerceAtLeast(FLOOR_DBFS)
    }

    /** Rounded percentage of zero samples among the first [count]. */
    fun zeroPercent(samples: ShortArray, count: Int): Int {
        val n = count.coerceIn(0, samples.size)
        if (n == 0) return 100
        var zeros = 0
        for (i in 0 until n) if (samples[i].toInt() == 0) zeros++
        return (zeros * 100.0 / n).toInt()
    }
}
