package org.evensteven.phone.service.moonshine

import java.util.concurrent.atomic.AtomicReference
import org.evensteven.phone.sip.LegRtfSnapshot

/**
 * Call-lifetime RTF distribution behind [LegRtfSnapshot] (#834).
 *
 * The sample definition is exactly DESIGN-B 6.2's analysis-pass attribution,
 * shared with [KeepUpDetector.onPass]: one sample per pass, RTF = processing
 * wall seconds / audio seconds fed since the previous pass (idle waits
 * excluded). Probe passes while paused ([LegDecoderCore] runProbe) are a
 * resume-control measurement over discarded audio, not steady-state decode,
 * and are not recorded here. [KeepUpDetector] owns the 2 s window used for
 * DETECTION; this class owns the whole-call REPORT: aggregate, exact max and
 * a bounded histogram for p50/p95.
 *
 * Threading: [onPass] runs on the leg's decoder thread only (single writer).
 * Every reader gets one immutable [State] through [AtomicReference] - a
 * single atomic read, no lock, no shared mutable array - and nothing here
 * ever runs on the audio thread. The per-pass histogram copy is at most
 * [BUCKETS] ints every ~200 ms, negligible next to one native inference.
 */
internal class RtfAccumulator {

    private class State(
        val passes: Long,
        val audioSec: Double,
        val wallSec: Double,
        val max: Double,
        val histogram: IntArray,
    )

    private val published = AtomicReference(State(0L, 0.0, 0.0, 0.0, IntArray(BUCKETS)))

    /** Decoder-thread private view; [published] is the cross-thread one. */
    private var writer = published.get()

    /** Decoder thread: records one analysis pass. */
    fun onPass(audioSec: Double, wallSec: Double) {
        if (!(audioSec > 0.0) || !(wallSec > 0.0)) return
        val rtf = wallSec / audioSec
        val histogram = writer.histogram.copyOf()
        histogram[bucketIndex(rtf)]++
        writer = State(
            passes = writer.passes + 1,
            audioSec = writer.audioSec + audioSec,
            wallSec = writer.wallSec + wallSec,
            max = maxOf(writer.max, rtf),
            histogram = histogram,
        )
        published.set(writer)
    }

    /**
     * Any thread except audio: the call-to-date measurement, or null when no
     * pass ran yet. p50/p95 are histogram estimates (bucket width
     * [BUCKET_WIDTH], bucket center reported, error <= half a bucket, clamped
     * to the exact [LegRtfSnapshot.max] so a percentile never exceeds it).
     */
    fun snapshot(): LegRtfSnapshot? {
        val state = published.get()
        if (state.passes == 0L) return null
        val max = state.max
        return LegRtfSnapshot(
            passes = state.passes,
            audioSec = state.audioSec,
            wallSec = state.wallSec,
            rtf = state.wallSec / state.audioSec,
            p50 = percentile(state.histogram, 0.50, max),
            p95 = percentile(state.histogram, 0.95, max),
            max = max,
        )
    }

    private fun bucketIndex(rtf: Double): Int =
        kotlin.math.round(rtf / BUCKET_WIDTH).toInt().coerceIn(0, BUCKETS - 1)

    /** Bucket center where the [q] quantile falls, never above the exact [max]. */
    private fun percentile(histogram: IntArray, q: Double, max: Double): Double {
        val total = histogram.sum()
        if (total <= 0) return 0.0
        val rank = maxOf(1, kotlin.math.ceil(q * total).toInt())
        var cumulative = 0
        for (index in histogram.indices) {
            cumulative += histogram[index]
            if (cumulative >= rank) {
                val center = if (index == BUCKETS - 1) max else index * BUCKET_WIDTH
                return minOf(center, max)
            }
        }
        return max
    }

    private companion object {
        /** RTF histogram bucket width: p50/p95 are exact within half of it. */
        const val BUCKET_WIDTH = 0.02

        /** [0, 4.0] in [BUCKET_WIDTH] steps plus the >= 4.0 overflow bucket. */
        const val BUCKETS = 201
    }
}
