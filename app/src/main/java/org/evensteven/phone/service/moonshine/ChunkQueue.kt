package org.evensteven.phone.service.moonshine

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-leg backend input queue: immutable 1280-sample (80 ms) chunks in a
 * lock-free queue with drop-oldest overflow (DESIGN-B 6.1).
 *
 * Producer: the caption drain thread (`Transcriber.pushPcm`). Consumer: this
 * leg's decoder thread. One producer and one consumer per leg.
 *
 * Overflow: the producer evicts the OLDEST queued chunk before offering the
 * new one. A full queue always means the decoder is behind - it is the
 * detector's primary signal - and the lag stays bounded at
 * capacity + one chunk (4 s + 80 ms). Counters are per evicted chunk so
 * "5 events = 400 ms lost" is exact.
 *
 * `size()` is an approximation under concurrent offer/poll (the count is a
 * separate atomic from the queue operations, DESIGN-B 6.1): it is only used
 * for occupancy telemetry and the detector, never for correctness.
 */
class ChunkQueue(
    private val capacityChunks: Int = 50,
    /** Whether an evicted chunk is speech, so that losing it is worth a gap. */
    private val isSpeech: (ShortArray) -> Boolean = { true },
) {

    class Chunk(
        val pcm: ShortArray,
        val capturedAtMs: Long,
        val generation: Long,
        /** Position in everything offered so far: a step of more than one means chunks were lost. */
        val ordinal: Long = 0L,
    )

    /** Producer only. */
    private var nextOrdinal = 0L

    private val queue = ConcurrentLinkedQueue<Chunk>()
    private val count = AtomicInteger(0)
    private val overflowEvents = AtomicLong(0)
    private val droppedSamples = AtomicLong(0)
    private val speechOverflowEvents = AtomicLong(0)

    /** Drain thread. Never blocks; evicts the oldest chunk on overflow. */
    fun offer(pcm: ShortArray, capturedAtMs: Long, generation: Long, capacity: Int = capacityChunks) {
        val limit = if (capacity > 0) capacity else capacityChunks
        while (count.get() >= limit) {
            val evicted = queue.poll() ?: break
            count.decrementAndGet()
            overflowEvents.incrementAndGet()
            droppedSamples.addAndGet(evicted.pcm.size.toLong())
            if (isSpeech(evicted.pcm)) speechOverflowEvents.incrementAndGet()
        }
        queue.offer(Chunk(pcm, capturedAtMs, generation, nextOrdinal++))
        count.incrementAndGet()
    }

    /** Decoder thread. */
    fun poll(): Chunk? = queue.poll()?.also { count.decrementAndGet() }

    /** Decoder thread: discard the backlog (pause/detect). */
    fun clear() {
        while (queue.poll() != null) count.decrementAndGet()
    }

    fun size(): Int = count.get().coerceAtLeast(0)

    fun occupancy(): Double =
        if (capacityChunks <= 0) 0.0 else size().toDouble() / capacityChunks

    fun capacity(): Int = capacityChunks

    /** Monotonic count of evicted chunks (one per 80 ms lost). */
    fun overflowEventCount(): Long = overflowEvents.get()

    /** The part of [overflowEventCount] that was speech; silence is no loss to the reader. */
    fun speechOverflowEventCount(): Long = speechOverflowEvents.get()

    /** Monotonic count of evicted samples. */
    fun droppedSampleCount(): Long = droppedSamples.get()
}
