package org.evensteven.phone.sip

/**
 * Delivery types for the shared per-leg PCM ring (#834, DESIGN-A 4/4b).
 *
 * The ring stores native-rate audio; drain converts to 16 kHz and delivers
 * either by push ([PcmChunkSink], Moonshine-style backends) or by pull
 * ([LegPcmWriter], ML Kit-style backends reading a PFD pipe). These types are
 * plain JVM: no Android imports.
 */

/**
 * One drained chunk of 16 kHz PCM16 mono, tagged with the race keys the
 * decoder needs (DESIGN-A 6).
 *
 * [startSeq] is the per-leg sample sequence of the first sample (monotonic
 * across the call, native-rate sample counting as produced by the ring).
 * [capturedAtMs] is `elapsedRealtime`-based capture time taken at enqueue, so
 * latency can be computed as first-partial minus capturedAtMs.
 */
class PcmChunk(
    val callKey: String,
    val direction: PcmTapDirection,
    val generation: Long,
    val startSeq: Long,
    val samples: ShortArray,
    val capturedAtMs: Long,
) {
    val sampleCount: Int get() = samples.size

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PcmChunk) return false
        return callKey == other.callKey &&
            direction == other.direction &&
            generation == other.generation &&
            startSeq == other.startSeq &&
            capturedAtMs == other.capturedAtMs &&
            samples.contentEquals(other.samples)
    }

    override fun hashCode(): Int {
        var result = callKey.hashCode()
        result = 31 * result + direction.hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + startSeq.hashCode()
        result = 31 * result + capturedAtMs.hashCode()
        result = 31 * result + samples.contentHashCode()
        return result
    }

    override fun toString(): String =
        "PcmChunk(callKey=$callKey, direction=$direction, generation=$generation, " +
            "startSeq=$startSeq, sampleCount=$sampleCount, capturedAtMs=$capturedAtMs)"
}

/** Push-mode consumer: receives 16 kHz chunks on the drain thread. */
fun interface PcmChunkSink {
    fun onChunk(chunk: PcmChunk)
}

/**
 * Pull-mode writer, implemented on the Android side where the pipe lives
 * (ParcelFileDescriptor is Android-only, so the implementation cannot live in
 * this module). The drain thread is the only caller, so backpressure
 * ([write] returning 0) blocks the drain thread, never the audio thread.
 *
 * A discontinuity is a STREAM BOUNDARY, never spliced-in silence:
 * [closeForGap] closes the current stream (the reader sees EOF) and a new
 * writer is opened for post-gap audio; [closeForCallEnd] closes it for good.
 */
interface LegPcmWriter {
    /**
     * Writes up to [count] samples from [samples] at [offset]; returns the
     * number of samples written (0 = the writer would block).
     */
    fun write(samples: ShortArray, offset: Int, count: Int): Int

    /** Discontinuity boundary: flush and close the current stream (EOF). */
    fun closeForGap(gap: GapEvent)

    /** Call ended: flush and close; no reopen. */
    fun closeForCallEnd()
}

/** Outcome of one drain pass on the consumer thread. */
data class DrainResult(
    val samplesDrained: Int,
    val chunksDelivered: Int,
    val gapsDelivered: Int,
    /** True when the drain stopped because the consumer was not ready (writer returned 0). */
    val backpressured: Boolean,
)

/** Why the seam lost audio. Category-only: never carries sample content. */
enum class GapReason {
    /** Ring was full; the oldest unread audio was dropped. */
    OVERFLOW,

    /** Media was paused (hold, SIM interruption, engine pause). */
    PAUSE,

    /** NEAR was muted; muted microphone audio is never enqueued. */
    MUTE,
}

/**
 * One discontinuity on one leg: the decoder resets after it, no stitching
 * across the lost span (DESIGN-A 4). [firstSeq]..[lastSeq] is the lost span in
 * per-leg sample sequence numbers; [droppedSamples] counts samples lost
 * (may be an estimate for pause spans, exact for overflow drops).
 */
data class GapEvent(
    val callKey: String,
    val direction: PcmTapDirection,
    val reason: GapReason,
    val firstSeq: Long,
    val lastSeq: Long,
    val droppedSamples: Long,
    val droppedMs: Long,
    val sampleRateHz: Int,
    val wallTimeMs: Long,
    val fillRatioAtEvent: Float,
)

/**
 * Per-leg telemetry snapshot (detection input only; thresholds belong to the
 * engine designs). Counts are monotonic over the life of one leg.
 */
data class TapTelemetry(
    val callKey: String,
    val direction: PcmTapDirection,
    val capacityMs: Int,
    val capacitySamples: Int,
    val filledSamples: Int,
    val sampleRateHz: Int,
    val enqueuedSamples: Long,
    val consumedSamples: Long,
    val droppedSamples: Long,
    val overflowEvents: Long,
    val pausedSkippedSamples: Long,
    val mutedSkippedSamples: Long,
    val gapEpoch: Long,
) {
    val fillRatio: Float
        get() = if (capacitySamples <= 0) 0f else filledSamples.toFloat() / capacitySamples
}
