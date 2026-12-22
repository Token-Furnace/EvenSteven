package org.evensteven.phone.sip

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Per-call PCM tap queue (#834, foundation slice E): one native-rate ring per
 * direction ([PcmTapDirection]), drained on a consumer thread into 16 kHz
 * chunks ([LegPcmStream.drainToCallback]) or into a [LegPcmWriter]
 * ([LegPcmStream.drainToWriter]).
 *
 * Threading: SPSC per leg - a single producer thread (the engine audio
 * callback calling [onPcmFrames]) and a single consumer thread (the drain
 * calls). [telemetry], [generation], [setGeneration], [LegPcmStream.telemetry]
 * and [LegPcmStream.gapEpoch] are safe from any thread: they read atomics
 * only and never take the ring lock.
 *
 * Overflow race (design D): when the ring is full the producer drops the
 * oldest unread samples. In a purely lock-free SPSC ring the producer
 * overwriting a slot the consumer is copying could hand the consumer a chunk
 * mixing pre- and post-drop audio. Mixed samples straddling a discontinuity
 * are harmless because they are discarded by the reset: the single coalesced
 * [GapReason.OVERFLOW] event tells the consumer to throw away everything up
 * to the gap and restart at the newest audio, so a torn chunk is never
 * decoded as continuous speech. This implementation goes one step further
 * and makes the drop-oldest + batch-copy atomic under a short lock (bounded
 * by one batch copy), so a delivered chunk is never torn in the first place;
 * the gap/reset contract above is unchanged. The lock is never held while
 * calling a sink, writer, gap listener or the clock lambda.
 *
 * Allocation: steady-state [onPcmFrames] copies into the preallocated ring
 * and allocates nothing. The two deliberate exceptions are a producer-rate
 * change (the ring capacity is recomputed, so the flat arrays are
 * reallocated and unread samples carried over) and growth of the
 * preallocated pending-gap table beyond its initial entries (only when more
 * than that many undelivered gaps accumulate).
 *
 * Capture time: one timestamp entry per fixed block of [BLOCK_SAMPLES]
 * native samples (stored in flat arrays parallel to the ring, never
 * per-sample objects). A chunk's `capturedAtMs` is interpolated from the
 * block entry covering its first sample, using the enqueue-time clock for
 * that block, so the error is the frame-arrival jitter plus at most one
 * block of sample-time interpolation (well under the 20 ms budget at all
 * telephony rates).
 *
 * Accounting (see [TapTelemetry]): every produced sample is counted exactly
 * once as enqueued (attempted into the ring), pause-skipped or
 * mute-skipped. An enqueued sample is later exactly one of consumed,
 * dropped (displaced by overflow before being read) or still filled.
 * Hence `enqueued + pausedSkipped + mutedSkipped == produced` and
 * `consumed + dropped + filled + pausedSkipped + mutedSkipped == produced`
 * hold at every quiescent point. `enqueuedSamples` is monotonic (samples
 * later dropped were enqueued first), so it is not part of the second sum.
 */
class PcmTapQueue(
    private val callKey: String,
    capacityMs: Int = 1500,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : PcmTapSink {

    /** [capacityMs] clamped to the supported 1000..1500 ms window. */
    private val clampedCapacityMs: Int = capacityMs.coerceIn(MIN_CAPACITY_MS, MAX_CAPACITY_MS)

    private val generationAtomic = AtomicLong(0L)

    // Lenient lifecycle: the queue is constructed for one known callKey, so
    // it accepts frames for that call from construction; tapStarted is still
    // honoured (idempotent) and tapStopped/close() are terminal. Frames for
    // a different callKey, or after stop/close, are dropped.
    private val runningAtomic = AtomicBoolean(true)

    private val nearLeg = LegPcmStream(callKey, PcmTapDirection.NEAR, clampedCapacityMs, nowMs) {
        generationAtomic.get()
    }
    private val farLeg = LegPcmStream(callKey, PcmTapDirection.FAR, clampedCapacityMs, nowMs) {
        generationAtomic.get()
    }

    override fun tapStarted(callKey: String) {
        if (callKey == this.callKey) {
            runningAtomic.set(true)
        }
    }

    override fun onPcmFrames(
        callKey: String,
        direction: PcmTapDirection,
        samples: ShortArray,
        sampleRateHz: Int,
    ) {
        if (callKey != this.callKey || !runningAtomic.get()) return
        leg(direction).enqueue(samples, sampleRateHz)
    }

    override fun tapStopped(callKey: String) {
        if (callKey == this.callKey) {
            runningAtomic.set(false)
            close()
        }
    }

    override fun tapPaused(callKey: String, direction: PcmTapDirection) {
        if (callKey == this.callKey) {
            leg(direction).pause()
        }
    }

    override fun tapResumed(callKey: String, direction: PcmTapDirection) {
        if (callKey == this.callKey) {
            leg(direction).resume()
        }
    }

    override fun tapDropped(
        callKey: String,
        direction: PcmTapDirection,
        droppedSamples: Long,
        sampleRateHz: Int,
    ) {
        if (callKey != this.callKey || !runningAtomic.get()) return
        leg(direction).reportSeamDrop(droppedSamples, sampleRateHz)
    }

    override fun tapNearMuted(callKey: String, muted: Boolean) {
        if (callKey == this.callKey) {
            nearLeg.setMuted(muted)
        }
    }

    override fun tapGap(
        callKey: String,
        direction: PcmTapDirection,
        droppedSamples: Long,
        sampleRateHz: Int,
    ) {
        if (callKey != this.callKey || !runningAtomic.get()) return
        leg(direction).injectGap(GapReason.OVERFLOW, droppedSamples, sampleRateHz)
    }

    /** The stream for [direction]; the same instance for the life of this queue. */
    fun leg(direction: PcmTapDirection): LegPcmStream =
        if (direction == PcmTapDirection.NEAR) nearLeg else farLeg

    /** Current captured generation (0 until [setGeneration] is called). */
    fun generation(): Long = generationAtomic.get()

    /**
     * Captures the call generation the engine/coordinator is on. Chunks carry
     * the generation read once at the start of each drain pass, so a change
     * here is reflected on the next drain pass. Engines never invent it.
     */
    fun setGeneration(generation: Long) {
        generationAtomic.set(generation)
    }

    /**
     * Call end: closes both legs (producer stops; buffered audio can still
     * be drained). Idempotent. For a leg whose writer is already known and
     * idle (nothing buffered, no pending gaps), `closeForCallEnd` is sent
     * here; otherwise it is sent by the drain that finishes the backlog.
     */
    fun close() {
        runningAtomic.set(false)
        nearLeg.closeFromCallEnd()
        farLeg.closeFromCallEnd()
    }

    private companion object {
        const val MIN_CAPACITY_MS: Int = 1000
        const val MAX_CAPACITY_MS: Int = 1500
    }
}

/**
 * One leg (one [PcmTapDirection]) of a [PcmTapQueue]: the native-rate ring
 * plus its consumer-side drain state (resampler, pending writer output).
 *
 * Drains are single-consumer: call [drainToCallback]/[drainToWriter] from
 * one thread at a time. Gaps are delivered in stream order interleaved with
 * the audio they bound: pre-gap audio first, then the gap, then post-gap
 * audio - which for the writer path means `closeForGap` closes the pre-gap
 * stream before any post-gap sample is written.
 */
class LegPcmStream internal constructor(
    private val callKey: String,
    private val direction: PcmTapDirection,
    capacityMs: Int,
    private val nowMs: () -> Long,
    private val generationProvider: () -> Long,
) {
    /** Clamped ring capacity in milliseconds (1000..1500). */
    private val clampedCapacityMs: Int = capacityMs.coerceIn(1000, 1500)

    /** Guards ring arrays/indices and producer control state. Never held across callbacks. */
    private val lock = Any()

    // --- telemetry atomics (read lock-free by telemetry()) ---
    private val enqueuedAtomic = AtomicLong(0L)
    private val consumedAtomic = AtomicLong(0L)
    private val droppedAtomic = AtomicLong(0L)
    private val overflowEventsAtomic = AtomicLong(0L)
    private val pausedSkippedAtomic = AtomicLong(0L)
    private val mutedSkippedAtomic = AtomicLong(0L)
    private val gapEpochAtomic = AtomicLong(0L)
    private val closedAtomic = AtomicBoolean(false)

    @Volatile private var currentRateHz: Int = DEFAULT_RATE_HZ
    @Volatile private var capacitySamplesVolatile: Int =
        DEFAULT_RATE_HZ * clampedCapacityMs / 1000
    @Volatile private var gapListener: ((GapEvent) -> Unit)? = null
    @Volatile private var lastWriterRef: LegPcmWriter? = null
    @Volatile private var hasPendingOutputVolatile: Boolean = false
    @Volatile private var pendingGapCountVolatile: Int = 0

    // --- ring state (guarded by lock) ---
    private var buffer: ShortArray = ShortArray(capacitySamplesVolatile)
    private var seqRing: LongArray = LongArray(capacitySamplesVolatile)
    private var blockFirstSeq: LongArray = LongArray(blockSlotsFor(capacitySamplesVolatile)) { -1L }
    private var blockTimeMs: LongArray = LongArray(blockSlotsFor(capacitySamplesVolatile))
    private var currentRateLocked: Int = DEFAULT_RATE_HZ
    private var headPos: Long = 0L
    private var tailPos: Long = 0L
    private var nextProducedSeq: Long = 0L
    private var lastEnqueuedSeq: Long = -1L
    private var consumerNextSeq: Long = 0L

    // --- producer control state (guarded by lock) ---
    private var pausedLocked: Boolean = false
    private var mutedLocked: Boolean = false
    private var pausedSpanFirst: Long = 0L
    private var pausedSpanLast: Long = -1L
    private var pausedSpanCount: Long = 0L
    private var pausedSpanRateHz: Int = DEFAULT_RATE_HZ
    private var mutedSpanFirst: Long = 0L
    private var mutedSpanLast: Long = -1L
    private var mutedSpanCount: Long = 0L
    private var mutedSpanRateHz: Int = DEFAULT_RATE_HZ

    // --- pending gaps, FIFO in a preallocated table (guarded by lock) ---
    private var pendingGaps: Array<PendingGap> = Array(INITIAL_PENDING_GAPS) { PendingGap() }
    private var pendingHeadIndex: Int = 0
    private var pendingCountLocked: Int = 0

    // --- consumer-only state (drain thread) ---
    private var nativeScratch: ShortArray = ShortArray(INITIAL_SCRATCH_SAMPLES)
    private var activeResampler: Pcm16kResampler? = null
    private var activeResamplerRateHz: Int = 0
    private var pendingOutput: ShortArray? = null
    private var pendingOutputOffset: Int = 0
    private var pendingNativeCount: Long = 0L
    private var pendingStartSeq: Long = 0L
    private var pendingCapturedAtMs: Long = 0L

    /** Writer instance already sent closeForCallEnd (guarded by lock claim). */
    private var callEndNotifiedWriter: LegPcmWriter? = null

    private class PendingGap {
        var reason: GapReason = GapReason.OVERFLOW
        var firstSeq: Long = 0L
        var lastSeq: Long = -1L
        var droppedSamples: Long = 0L
        var droppedMs: Long = 0L
        var sampleRateHz: Int = DEFAULT_RATE_HZ
        var wallTimeMs: Long = 0L
        var fillRatioAtEvent: Float = 0f
    }

    /** Snapshot of one copied native batch (samples live in the consumer scratch). */
    private class Batch(
        val count: Int,
        val startSeq: Long,
        val capturedAtMs: Long,
        val rateHz: Int,
    )

    // ------------------------------------------------------------------
    // Producer path (called by PcmTapQueue.onPcmFrames on the audio thread)
    // ------------------------------------------------------------------

    /**
     * Copies one frame into the ring. Steady state allocates nothing and
     * returns as soon as the samples are copied. Invalid rates and frames
     * after close are ignored; frames with an empty sample array only apply
     * a producer-rate change.
     */
    internal fun enqueue(samples: ShortArray, sampleRateHz: Int) {
        if (sampleRateHz <= 0 || closedAtomic.get()) return
        if (samples.isEmpty()) {
            val capturedMs = nowMs()
            synchronized(lock) {
                if (!closedAtomic.get() && sampleRateHz != currentRateLocked) {
                    resizeLocked(sampleRateHz, capturedMs)
                }
            }
            return
        }
        val frameNowMs = nowMs()
        synchronized(lock) {
            if (closedAtomic.get()) return
            if (sampleRateHz != currentRateLocked) {
                resizeLocked(sampleRateHz, frameNowMs)
            }
            val frameStartSeq = nextProducedSeq
            nextProducedSeq += samples.size.toLong()
            val n = samples.size

            if (pausedLocked) {
                pausedSkippedAtomic.addAndGet(n.toLong())
                if (pausedSpanCount == 0L) pausedSpanFirst = frameStartSeq
                pausedSpanLast = frameStartSeq + n - 1L
                pausedSpanCount += n.toLong()
                pausedSpanRateHz = currentRateLocked
                return
            }
            if (mutedLocked) {
                mutedSkippedAtomic.addAndGet(n.toLong())
                if (mutedSpanCount == 0L) mutedSpanFirst = frameStartSeq
                mutedSpanLast = frameStartSeq + n - 1L
                mutedSpanCount += n.toLong()
                mutedSpanRateHz = currentRateLocked
                return
            }

            val cap = buffer.size
            val filledBefore = (tailPos - headPos).toInt()
            var incomingDrop = 0
            if (filledBefore + n > cap) {
                val dropTotal = (filledBefore + n - cap).toLong()
                incomingDrop = maxOf(0L, dropTotal - filledBefore.toLong()).toInt()
                val droppedFirstSeq: Long
                val droppedLastSeq: Long
                if (filledBefore > 0) {
                    droppedFirstSeq = seqRing[(headPos % cap).toInt()]
                    droppedLastSeq = if (dropTotal <= filledBefore.toLong()) {
                        seqRing[((headPos + dropTotal - 1L) % cap).toInt()]
                    } else {
                        frameStartSeq + incomingDrop - 1L
                    }
                } else {
                    droppedFirstSeq = frameStartSeq
                    droppedLastSeq = frameStartSeq + incomingDrop - 1L
                }
                val oldDropped = minOf(dropTotal, filledBefore.toLong()).toInt()
                headPos += oldDropped.toLong()
                // Enqueued is added before dropped so a lock-free telemetry
                // snapshot never sees a negative derived fill.
                enqueuedAtomic.addAndGet(n.toLong())
                droppedAtomic.addAndGet(dropTotal)
                appendOrExtendOverflowLocked(
                    firstSeq = droppedFirstSeq,
                    lastSeq = droppedLastSeq,
                    droppedSamples = dropTotal,
                    rateHz = currentRateLocked,
                    wallTimeMs = frameNowMs,
                )
            } else {
                enqueuedAtomic.addAndGet(n.toLong())
            }

            val survivingCount = n - incomingDrop
            val survivingStartSeq = frameStartSeq + incomingDrop.toLong()
            val survivingEndSeq = frameStartSeq + n - 1L
            val tailIndex = (tailPos % cap).toInt()
            val firstChunk = minOf(survivingCount, cap - tailIndex)
            System.arraycopy(samples, incomingDrop, buffer, tailIndex, firstChunk)
            if (survivingCount > firstChunk) {
                System.arraycopy(samples, incomingDrop + firstChunk, buffer, 0, survivingCount - firstChunk)
            }
            for (i in 0 until survivingCount) {
                seqRing[((tailPos + i) % cap).toInt()] = survivingStartSeq + i
            }
            recordTimestampSegmentsLocked(
                frameStartSeq = frameStartSeq,
                survivingStartSeq = survivingStartSeq,
                survivingEndSeq = survivingEndSeq,
                incomingDropped = incomingDrop,
                frameNowMs = frameNowMs,
            )
            tailPos += survivingCount.toLong()
            if (survivingCount > 0) {
                lastEnqueuedSeq = survivingEndSeq
            }
        }
    }

    /** Records one block timestamp entry wherever a new block segment starts in the surviving range. */
    private fun recordTimestampSegmentsLocked(
        frameStartSeq: Long,
        survivingStartSeq: Long,
        survivingEndSeq: Long,
        incomingDropped: Int,
        frameNowMs: Long,
    ) {
        if (survivingEndSeq < survivingStartSeq) return
        var segSeq = survivingStartSeq
        var prevSeq = if (incomingDropped > 0) survivingStartSeq - 2L else lastEnqueuedSeq
        while (segSeq <= survivingEndSeq) {
            val isSegmentStart =
                segSeq % BLOCK_SAMPLES == 0L || prevSeq != segSeq - 1L
            if (isSegmentStart) {
                val ts = frameNowMs + (segSeq - frameStartSeq) * 1000L / currentRateLocked.toLong()
                recordTimestampSegmentLocked(segSeq, ts)
            }
            val nextBoundary = (segSeq / BLOCK_SAMPLES + 1L) * BLOCK_SAMPLES
            segSeq = minOf(nextBoundary, survivingEndSeq + 1L)
            prevSeq = segSeq - 1L
        }
    }

    private fun recordTimestampSegmentLocked(seq: Long, capturedAtMs: Long) {
        val slots = blockFirstSeq.size
        val index = ((seq / BLOCK_SAMPLES) % slots).toInt()
        blockFirstSeq[index] = seq
        blockTimeMs[index] = capturedAtMs
    }

    private fun timestampForSeqLocked(seq: Long, rateHz: Int): Long =
        timestampFor(seq, rateHz, blockFirstSeq, blockTimeMs)

    private fun timestampFor(
        seq: Long,
        rateHz: Int,
        firstSeqTable: LongArray,
        timeTable: LongArray,
    ): Long {
        val slots = firstSeqTable.size
        val index = ((seq / BLOCK_SAMPLES) % slots).toInt()
        val first = firstSeqTable[index]
        if (first < 0L) return 0L
        val offset = (seq - first).coerceIn(0L, BLOCK_SAMPLES - 1L)
        return timeTable[index] + offset * 1000L / rateHz.toLong()
    }

    /**
     * Recomputes the ring capacity for a new producer rate, carrying unread
     * samples over (dropping the oldest excess as an overflow if the new
     * ring is smaller than the backlog). Caller holds [lock].
     */
    private fun resizeLocked(newRateHz: Int, wallTimeMs: Long) {
        val oldRateHz = currentRateLocked
        val newCapacity = (newRateHz.toLong() * clampedCapacityMs.toLong() / 1000L)
            .coerceAtLeast(1L).toInt()
        if (newCapacity == buffer.size) {
            currentRateLocked = newRateHz
            currentRateHz = newRateHz
            return
        }
        val oldBuffer = buffer
        val oldSeq = seqRing
        val oldCap = oldBuffer.size
        val oldFilled = (tailPos - headPos).toInt()
        var droppedDueResize = 0L
        if (oldFilled > newCapacity) {
            droppedDueResize = (oldFilled - newCapacity).toLong()
            val firstDropped = oldSeq[(headPos % oldCap).toInt()]
            val lastDropped = oldSeq[((headPos + droppedDueResize - 1L) % oldCap).toInt()]
            droppedAtomic.addAndGet(droppedDueResize)
            appendOrExtendOverflowLocked(firstDropped, lastDropped, droppedDueResize, oldRateHz, wallTimeMs)
        }
        val surviving = oldFilled - droppedDueResize.toInt()
        val newBuffer = ShortArray(newCapacity)
        val newSeq = LongArray(newCapacity)
        if (surviving > 0) {
            val srcStart = ((headPos + droppedDueResize) % oldCap).toInt()
            val firstChunk = minOf(surviving, oldCap - srcStart)
            System.arraycopy(oldBuffer, srcStart, newBuffer, 0, firstChunk)
            System.arraycopy(oldSeq, srcStart, newSeq, 0, firstChunk)
            if (surviving > firstChunk) {
                System.arraycopy(oldBuffer, 0, newBuffer, firstChunk, surviving - firstChunk)
                System.arraycopy(oldSeq, 0, newSeq, firstChunk, surviving - firstChunk)
            }
        }
        // Rebuild block timestamps for the carried samples (lookups still
        // read the old tables via the field references at this point).
        val slots = blockSlotsFor(newCapacity)
        val newBlockFirst = LongArray(slots) { -1L }
        val newBlockTime = LongArray(slots)
        if (surviving > 0) {
            for (i in 0 until surviving) {
                val seq = newSeq[i]
                val isSegmentStart = i == 0 || seq % BLOCK_SAMPLES == 0L || seq != newSeq[i - 1] + 1L
                if (isSegmentStart) {
                    val index = ((seq / BLOCK_SAMPLES) % slots).toInt()
                    newBlockFirst[index] = seq
                    newBlockTime[index] = timestampFor(seq, oldRateHz, blockFirstSeq, blockTimeMs)
                }
            }
        }
        buffer = newBuffer
        seqRing = newSeq
        blockFirstSeq = newBlockFirst
        blockTimeMs = newBlockTime
        headPos = 0L
        tailPos = surviving.toLong()
        currentRateLocked = newRateHz
        currentRateHz = newRateHz
        capacitySamplesVolatile = newCapacity
    }

    // ------------------------------------------------------------------
    // Producer control: pause / mute
    // ------------------------------------------------------------------

    /** Pauses this leg: subsequent frames are skipped, buffered audio is kept. */
    fun pause() {
        synchronized(lock) {
            pausedLocked = true
        }
    }

    /**
     * Injects one externally detected discontinuity (a native staging ring
     * below this queue overflowed): [droppedSamples] were lost before they
     * could be enqueued. The gap carries an empty sequence span (this ring
     * never saw those samples) but the real dropped count and rate, so the
     * decoder resets exactly as for a local overflow.
     */
    fun injectGap(reason: GapReason, droppedSamples: Long, sampleRateHz: Int) {
        if (droppedSamples <= 0L) return
        val wallTimeMs = nowMs()
        synchronized(lock) {
            if (closedAtomic.get()) return
            val seq = nextProducedSeq
            // K16: a native overflow inside an already-open discontinuity
            // episode (pause/mute span, earlier overflow) extends THAT gap
            // instead of appending a second reset for the same episode.
            if (!tryMergeIntoLastGapLocked(reason, seq, seq - 1L, droppedSamples)) {
                appendPendingGapLocked(
                    reason = reason,
                    firstSeq = seq,
                    lastSeq = seq - 1L,
                    droppedSamples = droppedSamples,
                    rateHz = if (sampleRateHz > 0) sampleRateHz else currentRateLocked,
                    wallTimeMs = wallTimeMs,
                    fillRatioAtEvent = fillRatioLocked(),
                )
                // K16: an injected seam gap is an overflow event too.
                overflowEventsAtomic.incrementAndGet()
            }
        }
    }

    /**
     * Resumes this leg. If any samples were skipped while paused, exactly one
     * [GapReason.PAUSE] gap over the skipped span is queued for the next drain.
     */
    fun resume() {
        val wallTimeMs = nowMs()
        synchronized(lock) {
            if (!pausedLocked) return
            pausedLocked = false
            if (pausedSpanCount > 0L) {
                if (!tryMergeIntoLastGapLocked(GapReason.PAUSE, pausedSpanFirst, pausedSpanLast, pausedSpanCount)) {
                    appendPendingGapLocked(
                        reason = GapReason.PAUSE,
                        firstSeq = pausedSpanFirst,
                        lastSeq = pausedSpanLast,
                        droppedSamples = pausedSpanCount,
                        rateHz = pausedSpanRateHz,
                        wallTimeMs = wallTimeMs,
                        fillRatioAtEvent = fillRatioLocked(),
                    )
                }
                pausedSpanCount = 0L
                pausedSpanLast = -1L
            }
        }
    }

    /**
     * Mutes/unmutes this leg. NEAR only: on a FAR leg this is a no-op (mute
     * is a microphone gate; FAR audio is the peer's downlink). While muted,
     * NEAR frames are never enqueued; on unmute exactly one
     * [GapReason.MUTE] gap over the muted span is queued if anything was
     * skipped. If a leg is both paused and muted, a frame is counted as
     * pause-skipped (pause takes precedence).
     */
    fun setMuted(muted: Boolean) {
        if (direction != PcmTapDirection.NEAR) return
        val wallTimeMs = if (muted) 0L else nowMs()
        synchronized(lock) {
            if (!muted) {
                if (!mutedLocked) return
                mutedLocked = false
                if (mutedSpanCount > 0L) {
                    if (!tryMergeIntoLastGapLocked(GapReason.MUTE, mutedSpanFirst, mutedSpanLast, mutedSpanCount)) {
                        appendPendingGapLocked(
                            reason = GapReason.MUTE,
                            firstSeq = mutedSpanFirst,
                            lastSeq = mutedSpanLast,
                            droppedSamples = mutedSpanCount,
                            rateHz = mutedSpanRateHz,
                            wallTimeMs = wallTimeMs,
                            fillRatioAtEvent = fillRatioLocked(),
                        )
                    }
                    mutedSpanCount = 0L
                    mutedSpanLast = -1L
                }
            } else {
                mutedLocked = true
            }
        }
    }

    /**
     * The native seam lost [droppedSamples] samples for this leg before they
     * reached the queue. Queues one OVERFLOW gap at the current stream
     * boundary (zero-width span, honest dropped count) so the decoder resets.
     * No audio is invented and the sequence accounting is unchanged.
     */
    fun reportSeamDrop(droppedSamples: Long, rateHz: Int) {
        if (droppedSamples <= 0) return
        val wallTimeMs = nowMs()
        synchronized(lock) {
            if (closedAtomic.get()) return
            val boundary = nextProducedSeq
            appendOrExtendOverflowLocked(
                firstSeq = boundary,
                lastSeq = boundary - 1L,
                droppedSamples = droppedSamples,
                rateHz = if (rateHz > 0) rateHz else currentRateLocked,
                wallTimeMs = wallTimeMs,
            )
        }
    }

    // ------------------------------------------------------------------
    // Pending gaps (guarded by lock)
    // ------------------------------------------------------------------

    private fun fillRatioLocked(): Float {
        val filled = (tailPos - headPos).toInt()
        return if (buffer.isEmpty() || buffer.size == 0) 0f else filled.toFloat() / buffer.size.toFloat()
    }

    private fun appendPendingGapLocked(
        reason: GapReason,
        firstSeq: Long,
        lastSeq: Long,
        droppedSamples: Long,
        rateHz: Int,
        wallTimeMs: Long,
        fillRatioAtEvent: Float,
    ) {
        if (pendingCountLocked == pendingGaps.size) {
            growPendingGapsLocked()
        }
        val index = (pendingHeadIndex + pendingCountLocked) % pendingGaps.size
        val entry = pendingGaps[index]
        entry.reason = reason
        entry.firstSeq = firstSeq
        entry.lastSeq = lastSeq
        entry.droppedSamples = droppedSamples
        entry.droppedMs = if (rateHz > 0) droppedSamples * 1000L / rateHz.toLong() else 0L
        entry.sampleRateHz = rateHz
        entry.wallTimeMs = wallTimeMs
        entry.fillRatioAtEvent = fillRatioAtEvent
        pendingCountLocked += 1
        pendingGapCountVolatile = pendingCountLocked
        gapEpochAtomic.incrementAndGet()
    }

    /**
     * K16: folds a gap into the tail pending gap when it belongs to the same
     * discontinuity episode - i.e. it starts at (or inside) the position
     * right after the tail gap's span, so no audio was enqueued in between.
     * One reset per episode, whatever mix of pause/mute/native-overflow
     * produced it.
     *
     * Only episodes that involve an OVERFLOW merge: a plain PAUSE followed by
     * a MUTE stays two gaps (the reasons are part of the pinned contract and
     * each span is independently meaningful). Returns true when merged.
     */
    private fun tryMergeIntoLastGapLocked(
        reason: GapReason,
        firstSeq: Long,
        lastSeq: Long,
        droppedSamples: Long,
    ): Boolean {
        if (pendingCountLocked == 0) return false
        val lastIndex = (pendingHeadIndex + pendingCountLocked - 1) % pendingGaps.size
        val last = pendingGaps[lastIndex]
        if (last.reason != GapReason.OVERFLOW && reason != GapReason.OVERFLOW) return false
        if (firstSeq > last.lastSeq + 1L) return false
        if (lastSeq > last.lastSeq) last.lastSeq = lastSeq
        last.droppedSamples += droppedSamples
        last.droppedMs =
            if (last.sampleRateHz > 0) {
                last.droppedSamples * 1000L / last.sampleRateHz.toLong()
            } else {
                0L
            }
        return true
    }

    private fun appendOrExtendOverflowLocked(
        firstSeq: Long,
        lastSeq: Long,
        droppedSamples: Long,
        rateHz: Int,
        wallTimeMs: Long,
    ) {
        if (tryMergeIntoLastGapLocked(GapReason.OVERFLOW, firstSeq, lastSeq, droppedSamples)) return
        appendPendingGapLocked(
            reason = GapReason.OVERFLOW,
            firstSeq = firstSeq,
            lastSeq = lastSeq,
            droppedSamples = droppedSamples,
            rateHz = rateHz,
            wallTimeMs = wallTimeMs,
            fillRatioAtEvent = 1.0f,
        )
        overflowEventsAtomic.incrementAndGet()
    }

    private fun growPendingGapsLocked() {
        val old = pendingGaps
        val grown = Array(old.size * 2) { PendingGap() }
        for (i in 0 until pendingCountLocked) {
            val src = old[(pendingHeadIndex + i) % old.size]
            val dst = grown[i]
            dst.reason = src.reason
            dst.firstSeq = src.firstSeq
            dst.lastSeq = src.lastSeq
            dst.droppedSamples = src.droppedSamples
            dst.droppedMs = src.droppedMs
            dst.sampleRateHz = src.sampleRateHz
            dst.wallTimeMs = src.wallTimeMs
            dst.fillRatioAtEvent = src.fillRatioAtEvent
        }
        pendingGaps = grown
        pendingHeadIndex = 0
    }

    /**
     * Removes and returns the head pending gap if it is due: every ring
     * sample before the gap has been delivered or dropped. Caller holds [lock].
     */
    private fun pollGapIfDueLocked(): GapEvent? {
        if (pendingCountLocked == 0) return null
        val entry = pendingGaps[pendingHeadIndex]
        val filled = (tailPos - headPos).toInt()
        val due = if (filled > 0) {
            seqRing[(headPos % buffer.size).toInt()] > entry.lastSeq
        } else {
            consumerNextSeq >= entry.firstSeq
        }
        if (!due) return null
        val event = GapEvent(
            callKey = callKey,
            direction = direction,
            reason = entry.reason,
            firstSeq = entry.firstSeq,
            lastSeq = entry.lastSeq,
            droppedSamples = entry.droppedSamples,
            droppedMs = entry.droppedMs,
            sampleRateHz = entry.sampleRateHz,
            wallTimeMs = entry.wallTimeMs,
            fillRatioAtEvent = entry.fillRatioAtEvent,
        )
        pendingHeadIndex = (pendingHeadIndex + 1) % pendingGaps.size
        pendingCountLocked -= 1
        pendingGapCountVolatile = pendingCountLocked
        if (consumerNextSeq < entry.lastSeq + 1L) {
            consumerNextSeq = entry.lastSeq + 1L
        }
        return event
    }

    // ------------------------------------------------------------------
    // Consumer path (single drain thread)
    // ------------------------------------------------------------------

    /** Registers (or clears, with null) the listener for gaps on the callback path. */
    fun setGapListener(listener: ((GapEvent) -> Unit)?) {
        gapListener = listener
    }

    /**
     * Drains ready audio resampled to 16 kHz, emitting [PcmChunk]s of about
     * 1024 output samples (64 ms) to [sink]. Pending gaps are delivered to
     * the gap listener in stream order between the chunks they bound, each
     * exactly once. [maxChunks] caps chunks emitted by this call (gaps do
     * not count against it). The generation is read once at the start of the
     * pass. Works after close (drains the backlog).
     *
     * [DrainResult.samplesDrained] counts 16 kHz output samples emitted.
     */
    fun drainToCallback(sink: PcmChunkSink, maxChunks: Int = Int.MAX_VALUE): DrainResult {
        if (maxChunks <= 0) return DrainResult(0, 0, 0, false)
        val generation = generationProvider()
        var samplesDrained = 0
        var chunksDelivered = 0
        var gapsDelivered = 0
        while (chunksDelivered < maxChunks) {
            val pending = pendingOutput
            if (pending != null) {
                val remaining = pending.size - pendingOutputOffset
                if (remaining <= 0) {
                    completePendingOutput()
                    continue
                }
                val chunkSamples =
                    if (pendingOutputOffset == 0) pending
                    else pending.copyOfRange(pendingOutputOffset, pending.size)
                val startSeq = pendingStartSeq
                val capturedAtMs = pendingCapturedAtMs
                completePendingOutput()
                sink.onChunk(PcmChunk(callKey, direction, generation, startSeq, chunkSamples, capturedAtMs))
                samplesDrained += chunkSamples.size
                chunksDelivered += 1
                continue
            }
            var gapEvent: GapEvent? = null
            var batch: Batch? = null
            synchronized(lock) {
                val gap = pollGapIfDueLocked()
                if (gap != null) {
                    gapEvent = gap
                } else {
                    batch = copyBatchLocked(targetNativeForOutput(TARGET_OUTPUT_SAMPLES, currentRateLocked))
                }
            }
            val gapToDeliver = gapEvent
            if (gapToDeliver != null) {
                gapListener?.invoke(gapToDeliver)
                gapsDelivered += 1
                continue
            }
            val currentBatch = batch ?: break
            // `currentBatch` refers to nativeScratch, which only this thread touches.
            val output = resampleBatch(currentBatch)
            consumedAtomic.addAndGet(currentBatch.count.toLong())
            if (output.isEmpty()) {
                continue
            }
            sink.onChunk(
                PcmChunk(
                    callKey = callKey,
                    direction = direction,
                    generation = generation,
                    startSeq = currentBatch.startSeq,
                    samples = output,
                    capturedAtMs = currentBatch.capturedAtMs,
                ),
            )
            samplesDrained += output.size
            chunksDelivered += 1
        }
        return DrainResult(samplesDrained, chunksDelivered, gapsDelivered, false)
    }

    /**
     * Drains ready audio resampled to 16 kHz into [writer], writing at most
     * [maxSamples] output samples in this pass. Each pending gap is reported
     * with `writer.closeForGap(gap)` exactly once, in stream order before the
     * post-gap samples. If [LegPcmWriter.write] returns 0 the pass stops with
     * [DrainResult.backpressured] = true; the unwritten resampled samples are
     * held (counted as filled in telemetry) and retried first on the next
     * drain, so nothing is lost and no sample is written twice. Once the leg
     * is closed and this drain leaves nothing buffered (and no gaps pending),
     * `writer.closeForCallEnd()` is called exactly once for this writer.
     *
     * [DrainResult.samplesDrained] counts output samples accepted by the
     * writer; [DrainResult.chunksDelivered] counts resampled blocks whose
     * samples were fully accepted during this pass.
     */
    fun drainToWriter(writer: LegPcmWriter, maxSamples: Int = 4096): DrainResult {
        lastWriterRef = writer
        if (maxSamples <= 0) return DrainResult(0, 0, 0, false)
        var samplesDrained = 0
        var chunksDelivered = 0
        var gapsDelivered = 0
        var backpressured = false
        while (samplesDrained < maxSamples && !backpressured) {
            val pending = pendingOutput
            if (pending != null) {
                val remaining = pending.size - pendingOutputOffset
                if (remaining <= 0) {
                    completePendingOutput()
                    chunksDelivered += 1
                    continue
                }
                val toWrite = minOf(remaining, maxSamples - samplesDrained)
                val written = writer.write(pending, pendingOutputOffset, toWrite)
                if (written <= 0) {
                    backpressured = true
                    break
                }
                val accepted = minOf(written, toWrite)
                pendingOutputOffset += accepted
                samplesDrained += accepted
                if (pendingOutputOffset >= pending.size) {
                    completePendingOutput()
                    chunksDelivered += 1
                }
                continue
            }
            var gapEvent: GapEvent? = null
            var batch: Batch? = null
            synchronized(lock) {
                val gap = pollGapIfDueLocked()
                if (gap != null) {
                    gapEvent = gap
                } else {
                    val desiredOutput = minOf(TARGET_OUTPUT_SAMPLES, maxSamples - samplesDrained)
                    batch = copyBatchLocked(targetNativeForOutput(desiredOutput, currentRateLocked))
                }
            }
            val gapToDeliver = gapEvent
            if (gapToDeliver != null) {
                writer.closeForGap(gapToDeliver)
                gapsDelivered += 1
                continue
            }
            val currentBatch = batch ?: break
            val output = resampleBatch(currentBatch)
            if (output.isEmpty()) {
                consumedAtomic.addAndGet(currentBatch.count.toLong())
                continue
            }
            pendingOutput = output
            pendingOutputOffset = 0
            pendingNativeCount = currentBatch.count.toLong()
            pendingStartSeq = currentBatch.startSeq
            pendingCapturedAtMs = currentBatch.capturedAtMs
            hasPendingOutputVolatile = true
        }
        if (
            !backpressured &&
            closedAtomic.get() &&
            pendingOutput == null &&
            pendingGapCountVolatile == 0 &&
            derivedFilledSamples() == 0
        ) {
            tryNotifyCallEnd(writer)
        }
        return DrainResult(samplesDrained, chunksDelivered, gapsDelivered, backpressured)
    }

    /** Copies up to [maxNative] oldest unread ring samples into the consumer scratch. Caller holds [lock]. */
    private fun copyBatchLocked(maxNative: Int): Batch? {
        val cap = buffer.size
        if (cap == 0) return null
        val filled = (tailPos - headPos).toInt()
        if (filled <= 0) return null
        var limit = filled
        if (pendingCountLocked > 0) {
            val headEntry = pendingGaps[pendingHeadIndex]
            val ringHeadSeq = seqRing[(headPos % cap).toInt()]
            if (headEntry.firstSeq > ringHeadSeq) {
                limit = minOf(limit, (headEntry.firstSeq - ringHeadSeq).toInt())
            }
        }
        val count = minOf(maxNative, limit)
        if (count <= 0) return null
        if (nativeScratch.size < count) {
            nativeScratch = ShortArray(count)
        }
        val headIndex = (headPos % cap).toInt()
        val startSeq = seqRing[headIndex]
        val capturedAtMs = timestampForSeqLocked(startSeq, currentRateLocked)
        val firstChunk = minOf(count, cap - headIndex)
        System.arraycopy(buffer, headIndex, nativeScratch, 0, firstChunk)
        if (count > firstChunk) {
            System.arraycopy(buffer, 0, nativeScratch, firstChunk, count - firstChunk)
        }
        val lastCopiedSeq = seqRing[((headPos + count - 1L) % cap).toInt()]
        headPos += count.toLong()
        consumerNextSeq = lastCopiedSeq + 1L
        return Batch(count, startSeq, capturedAtMs, currentRateLocked)
    }

    private fun resampleBatch(batch: Batch): ShortArray {
        var resampler = activeResampler
        if (resampler == null || activeResamplerRateHz != batch.rateHz) {
            resampler = Pcm16kResampler(batch.rateHz, 16000)
            activeResampler = resampler
            activeResamplerRateHz = batch.rateHz
        }
        return resampler.process(nativeScratch, 0, batch.count)
    }

    private fun completePendingOutput() {
        consumedAtomic.addAndGet(pendingNativeCount)
        pendingOutput = null
        pendingOutputOffset = 0
        pendingNativeCount = 0L
        hasPendingOutputVolatile = false
    }

    private fun targetNativeForOutput(desiredOutput: Int, rateHz: Int): Int {
        val native = (desiredOutput.toLong() * rateHz.toLong() + 15999L) / 16000L
        return maxOf(1L, native).toInt()
    }

    // ------------------------------------------------------------------
    // Close / telemetry
    // ------------------------------------------------------------------

    internal fun closeFromCallEnd() {
        if (!closedAtomic.compareAndSet(false, true)) return
        val writer = lastWriterRef
        if (
            writer != null &&
            pendingOutput == null &&
            !hasPendingOutputVolatile &&
            pendingGapCountVolatile == 0 &&
            derivedFilledSamples() == 0
        ) {
            tryNotifyCallEnd(writer)
        }
    }

    /** Claims and sends closeForCallEnd to [writer] if this leg never sent it to that instance. */
    private fun tryNotifyCallEnd(writer: LegPcmWriter) {
        var shouldNotify = false
        synchronized(lock) {
            if (callEndNotifiedWriter !== writer) {
                callEndNotifiedWriter = writer
                shouldNotify = true
            }
        }
        if (shouldNotify) {
            writer.closeForCallEnd()
        }
    }

    /**
     * Lock-free snapshot: atomics plus the volatile rate/capacity. Filled is
     * derived as enqueued - dropped - consumed, which is exactly the ring
     * occupancy plus any resampled output held for a backpressured writer.
     */
    fun telemetry(): TapTelemetry =
        TapTelemetry(
            callKey = callKey,
            direction = direction,
            capacityMs = clampedCapacityMs,
            capacitySamples = capacitySamplesVolatile,
            filledSamples = derivedFilledSamples(),
            sampleRateHz = currentRateHz,
            enqueuedSamples = enqueuedAtomic.get(),
            consumedSamples = consumedAtomic.get(),
            droppedSamples = droppedAtomic.get(),
            overflowEvents = overflowEventsAtomic.get(),
            pausedSkippedSamples = pausedSkippedAtomic.get(),
            mutedSkippedSamples = mutedSkippedAtomic.get(),
            gapEpoch = gapEpochAtomic.get(),
        )

    /** Number of gap events created on this leg so far (one increment per gap). */
    fun gapEpoch(): Long = gapEpochAtomic.get()

    /** True after the owning queue stopped/closed this leg. Buffered audio can still be drained. */
    fun isClosed(): Boolean = closedAtomic.get()

    private fun derivedFilledSamples(): Int {
        val filled = enqueuedAtomic.get() - droppedAtomic.get() - consumedAtomic.get()
        return when {
            filled < 0L -> 0
            filled > Int.MAX_VALUE.toLong() -> Int.MAX_VALUE
            else -> filled.toInt()
        }
    }

    private companion object {
        const val DEFAULT_RATE_HZ: Int = 16000
        const val BLOCK_SAMPLES: Long = 128L
        const val TARGET_OUTPUT_SAMPLES: Int = 1024
        const val INITIAL_PENDING_GAPS: Int = 16
        const val INITIAL_SCRATCH_SAMPLES: Int = 1024

        fun blockSlotsFor(capacitySamples: Int): Int =
            (capacitySamples / BLOCK_SAMPLES).toInt() + 2
    }
}
