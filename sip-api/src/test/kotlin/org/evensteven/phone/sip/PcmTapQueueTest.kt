package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pins the per-leg PCM queue (#834 slice E): capacity clamp, ring absorb and
 * overflow behaviour, pause/mute gates, telemetry accounting, writer
 * backpressure/close semantics, generation capture, timestamps and the
 * single-producer/single-consumer stress path. All rates are 16 kHz
 * (passthrough) unless a test says otherwise, so delivered samples must
 * equal produced samples exactly.
 */
class PcmTapQueueTest {

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun produce(
        queue: PcmTapQueue,
        direction: PcmTapDirection,
        firstValue: Int,
        count: Int,
        rateHz: Int = 16000,
        frameSize: Int = 160,
    ) {
        var index = 0
        while (index < count) {
            val n = minOf(frameSize, count - index)
            val samples = ShortArray(n) { ((firstValue + index + it)).toShort() }
            queue.onPcmFrames("call", direction, samples, rateHz)
            index += n
        }
    }

    private fun produceSamples(
        queue: PcmTapQueue,
        direction: PcmTapDirection,
        samples: ShortArray,
        rateHz: Int,
        frameSize: Int = 160,
    ) {
        var offset = 0
        while (offset < samples.size) {
            val n = minOf(frameSize, samples.size - offset)
            queue.onPcmFrames("call", direction, samples.copyOfRange(offset, offset + n), rateHz)
            offset += n
        }
    }

    private fun drainAll(
        queue: PcmTapQueue,
        direction: PcmTapDirection,
        gaps: MutableList<GapEvent> = mutableListOf(),
    ): List<PcmChunk> {
        val chunks = mutableListOf<PcmChunk>()
        queue.leg(direction).setGapListener { gaps.add(it) }
        queue.leg(direction).drainToCallback(PcmChunkSink { chunks.add(it) })
        return chunks
    }

    private fun flatten(chunks: List<PcmChunk>): List<Short> =
        chunks.flatMap { it.samples.toList() }

    private fun expectedValues(firstValue: Int, count: Int): List<Short> =
        (0 until count).map { (firstValue + it).toShort() }

    /** Fake writer recording samples, gap events and an interleaved event log ("W:<firstValue>", "GAP", "END"). */
    private class FakeWriter : LegPcmWriter {
        var accepting: Boolean = true
        var maxPerWrite: Int = Int.MAX_VALUE
        var writesBeforeBlock: Int = Int.MAX_VALUE
        private var writeCalls: Int = 0
        val samples = mutableListOf<Short>()
        val gaps = mutableListOf<GapEvent>()
        val events = mutableListOf<String>()
        var callEndCount: Int = 0

        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            if (!accepting) return 0
            writeCalls += 1
            if (writeCalls > writesBeforeBlock) return 0
            val accepted = minOf(count, maxPerWrite)
            events.add("W:${samples[offset]}")
            for (i in offset until offset + accepted) {
                this.samples.add(samples[i])
            }
            return accepted
        }

        override fun closeForGap(gap: GapEvent) {
            gaps.add(gap)
            events.add("GAP:${gap.reason}")
        }

        override fun closeForCallEnd() {
            callEndCount += 1
            events.add("END")
        }
    }

    // ------------------------------------------------------------------
    // 1. Capacity clamp
    // ------------------------------------------------------------------

    @Test
    fun capacityMsIsClampedTo1000To1500() {
        val cases = listOf(
            Triple(100, 1000, 8000),
            Triple(5000, 1500, 12000),
            Triple(1500, 1500, 12000),
        )
        for ((requested, expectedMs, expectedSamplesAt8k) in cases) {
            val queue = PcmTapQueue("call", capacityMs = requested)
            // Before any frame the default rate is 16 kHz.
            assertEquals(
                "requested=$requested initial capacity",
                16000 * expectedMs / 1000,
                queue.leg(PcmTapDirection.NEAR).telemetry().capacitySamples,
            )
            produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 160, rateHz = 8000)
            val telemetry = queue.leg(PcmTapDirection.NEAR).telemetry()
            assertEquals("requested=$requested capacityMs", expectedMs, telemetry.capacityMs)
            assertEquals("requested=$requested capacitySamples@8k", expectedSamplesAt8k, telemetry.capacitySamples)
            assertEquals(8000, telemetry.sampleRateHz)
        }
        // Default constructor argument is 1500 ms.
        val defaultQueue = PcmTapQueue("call")
        assertEquals(24000, defaultQueue.leg(PcmTapDirection.FAR).telemetry().capacitySamples)
        assertEquals(1500, defaultQueue.leg(PcmTapDirection.FAR).telemetry().capacityMs)
    }

    // ------------------------------------------------------------------
    // 2. Half a second without draining is fully absorbed
    // ------------------------------------------------------------------

    @Test
    fun halfSecondWithoutDrainingIsFullyDeliveredLater() {
        val queue = PcmTapQueue("call")
        queue.tapStarted("call")
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 8000)
        val gaps = mutableListOf<GapEvent>()
        val chunks = drainAll(queue, PcmTapDirection.NEAR, gaps)
        assertTrue("no gap expected, got $gaps", gaps.isEmpty())
        assertEquals(expectedValues(0, 8000), flatten(chunks))
        assertEquals(0L, chunks.first().startSeq)
        for (chunk in chunks) {
            assertEquals(chunk.samples.size, chunk.sampleCount)
        }
        val telemetry = queue.leg(PcmTapDirection.NEAR).telemetry()
        assertEquals(8000L, telemetry.enqueuedSamples)
        assertEquals(8000L, telemetry.consumedSamples)
        assertEquals(0L, telemetry.droppedSamples)
        assertEquals(0, telemetry.filledSamples)
    }

    // ------------------------------------------------------------------
    // 3. Two seconds without draining overflows exactly once (oldest dropped)
    // ------------------------------------------------------------------

    @Test
    fun twoSecondsWithoutDrainingOverflowsOnceDroppingOldest() {
        var nowMs = 0L
        val queue = PcmTapQueue("call", nowMs = { nowMs })
        queue.tapStarted("call")
        // 2 s at 16 kHz in 10 ms frames; fake clock advances 10 ms per frame.
        var produced = 0
        while (produced < 32000) {
            nowMs = (produced / 160) * 10L
            produce(queue, PcmTapDirection.NEAR, firstValue = produced, count = 160)
            produced += 160
        }
        val before = queue.leg(PcmTapDirection.NEAR).telemetry()
        assertEquals(32000L, before.enqueuedSamples)
        assertEquals(8000L, before.droppedSamples)
        assertEquals(24000, before.filledSamples)

        val gaps = mutableListOf<GapEvent>()
        val chunks = drainAll(queue, PcmTapDirection.NEAR, gaps)
        assertEquals(1, gaps.size)
        val gap = gaps[0]
        assertEquals(GapReason.OVERFLOW, gap.reason)
        assertEquals(0L, gap.firstSeq)
        assertEquals(7999L, gap.lastSeq)
        assertEquals(8000L, gap.droppedSamples)
        assertEquals(500L, gap.droppedMs)
        assertEquals(16000, gap.sampleRateHz)
        assertEquals(1.0f, gap.fillRatioAtEvent, 0.0f)

        // Only the newest 1.5 s survive, in order.
        assertEquals(expectedValues(8000, 24000), flatten(chunks))
        assertTrue(
            "first delivered seq ${chunks.first().startSeq} must be > first produced seq 0",
            chunks.first().startSeq > 0L,
        )
        assertEquals(8000L, chunks.first().startSeq)
        // Sample 8000 arrived in frame 50 at t=500 ms: capture time within 20 ms.
        assertTrue(
            "capturedAtMs ${chunks.first().capturedAtMs} within 20ms of 500",
            kotlin.math.abs(chunks.first().capturedAtMs - 500L) <= 20L,
        )
    }

    // ------------------------------------------------------------------
    // 4. Overflow, drain, overflow again -> two distinct gap events
    // ------------------------------------------------------------------

    @Test
    fun overflowTwiceWithDrainBetweenGivesTwoGapEvents() {
        val queue = PcmTapQueue("call")
        val gaps = mutableListOf<GapEvent>()
        val leg = queue.leg(PcmTapDirection.NEAR)
        leg.setGapListener { gaps.add(it) }

        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 32000)
        leg.drainToCallback(PcmChunkSink { })
        assertEquals(1, gaps.size)

        produce(queue, PcmTapDirection.NEAR, firstValue = 32000, count = 32000)
        val chunks = mutableListOf<PcmChunk>()
        leg.drainToCallback(PcmChunkSink { chunks.add(it) })
        assertEquals(2, gaps.size)

        val second = gaps[1]
        assertEquals(GapReason.OVERFLOW, second.reason)
        assertEquals(32000L, second.firstSeq)
        assertEquals(39999L, second.lastSeq)
        assertEquals(8000L, second.droppedSamples)
        assertEquals(40000L, chunks.first().startSeq)
        assertEquals(2L, leg.gapEpoch())
        assertEquals(2L, leg.telemetry().overflowEvents)
    }

    // ------------------------------------------------------------------
    // 4b. Native seam drop -> one overflow gap at the boundary
    // ------------------------------------------------------------------

    @Test
    fun seamDropQueuesOneOverflowGapAndKeepsSequenceAccounting() {
        val queue = PcmTapQueue("call")
        val gaps = mutableListOf<GapEvent>()
        val leg = queue.leg(PcmTapDirection.NEAR)
        leg.setGapListener { gaps.add(it) }

        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        queue.tapDropped("call", PcmTapDirection.NEAR, droppedSamples = 480, sampleRateHz = 16000)
        // A second drop right after merges into the same overflow episode.
        queue.tapDropped("call", PcmTapDirection.NEAR, droppedSamples = 160, sampleRateHz = 16000)
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)

        val chunks = mutableListOf<PcmChunk>()
        leg.drainToCallback(PcmChunkSink { chunks.add(it) })

        assertEquals(1, gaps.size)
        val gap = gaps[0]
        assertEquals(GapReason.OVERFLOW, gap.reason)
        assertEquals(1600L, gap.firstSeq)
        assertEquals(1599L, gap.lastSeq)
        assertEquals(640L, gap.droppedSamples)
        assertEquals(40L, gap.droppedMs)
        // The dropped samples are not invented: sequence continues untouched.
        assertEquals(0L, chunks.first().startSeq)
        assertEquals(3200, flatten(chunks).size)

        // FAR leg and other calls are unaffected.
        assertEquals(0L, queue.leg(PcmTapDirection.FAR).gapEpoch())
        queue.tapDropped("other-call", PcmTapDirection.NEAR, droppedSamples = 10, sampleRateHz = 16000)
        assertEquals(1L, leg.gapEpoch())
    }

    @Test
    fun injectGapCountsOverflowTelemetry() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        val gaps = mutableListOf<GapEvent>()
        leg.setGapListener { gaps.add(it) }

        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        // K16: an injected seam gap is an overflow event and must be counted.
        leg.injectGap(GapReason.OVERFLOW, droppedSamples = 480, sampleRateHz = 16000)
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)

        val chunks = mutableListOf<PcmChunk>()
        leg.drainToCallback(PcmChunkSink { chunks.add(it) })

        assertEquals(1, gaps.size)
        assertEquals(GapReason.OVERFLOW, gaps[0].reason)
        assertEquals(1600L, gaps[0].firstSeq)
        assertEquals(1599L, gaps[0].lastSeq)
        assertEquals(480L, gaps[0].droppedSamples)
        assertEquals(1L, leg.telemetry().overflowEvents)
        assertEquals(3200, flatten(chunks).size)
    }

    @Test
    fun pauseSpanThenSeamDropInSameEpisodeGivesOneGap() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        val gaps = mutableListOf<GapEvent>()
        leg.setGapListener { gaps.add(it) }

        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        leg.pause()
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)
        leg.resume() // queues the PAUSE gap over 1600..3199
        // Same discontinuity episode: no audio was enqueued in between.
        leg.injectGap(GapReason.OVERFLOW, droppedSamples = 480, sampleRateHz = 16000)
        produce(queue, PcmTapDirection.NEAR, firstValue = 3200, count = 1600)

        val chunks = mutableListOf<PcmChunk>()
        leg.drainToCallback(PcmChunkSink { chunks.add(it) })

        // One reset for the whole episode (K16), not two.
        assertEquals(1, gaps.size)
        val gap = gaps[0]
        assertEquals(GapReason.PAUSE, gap.reason)
        assertEquals(1600L, gap.firstSeq)
        assertEquals(3199L, gap.lastSeq)
        assertEquals(1600L + 480L, gap.droppedSamples)
        // Pre-gap audio is delivered before the gap, post-gap after it.
        assertEquals(expectedValues(0, 1600) + expectedValues(3200, 1600), flatten(chunks))
    }

    @Test
    fun twoSeamDropsInOneEpisodeGiveOneGap() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        val gaps = mutableListOf<GapEvent>()
        leg.setGapListener { gaps.add(it) }

        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        leg.injectGap(GapReason.OVERFLOW, droppedSamples = 480, sampleRateHz = 16000)
        leg.injectGap(GapReason.OVERFLOW, droppedSamples = 160, sampleRateHz = 16000)
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)

        val chunks = mutableListOf<PcmChunk>()
        leg.drainToCallback(PcmChunkSink { chunks.add(it) })

        assertEquals(1, gaps.size)
        assertEquals(640L, gaps[0].droppedSamples)
        assertEquals(1L, leg.telemetry().overflowEvents)
        assertEquals(3200, flatten(chunks).size)
    }

    // ------------------------------------------------------------------
    // 5. Mute gate (NEAR only)
    // ------------------------------------------------------------------

    @Test
    fun muteGateSkipsNearOnlyAndReportsOneMuteGap() {
        val queue = PcmTapQueue("call")
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        queue.tapNearMuted("call", muted = true)
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)
        // While muted the NEAR ring still holds only the pre-mute audio.
        assertEquals(1600, queue.leg(PcmTapDirection.NEAR).telemetry().filledSamples)
        assertEquals(1600L, queue.leg(PcmTapDirection.NEAR).telemetry().mutedSkippedSamples)
        // FAR is unaffected by the NEAR mute.
        produce(queue, PcmTapDirection.FAR, firstValue = 10000, count = 3200)
        queue.tapNearMuted("call", muted = false)
        produce(queue, PcmTapDirection.NEAR, firstValue = 3200, count = 1600)

        val nearGaps = mutableListOf<GapEvent>()
        val nearChunks = drainAll(queue, PcmTapDirection.NEAR, nearGaps)
        assertEquals(expectedValues(0, 1600) + expectedValues(3200, 1600), flatten(nearChunks))
        assertEquals(1, nearGaps.size)
        assertEquals(GapReason.MUTE, nearGaps[0].reason)
        assertEquals(1600L, nearGaps[0].firstSeq)
        assertEquals(3199L, nearGaps[0].lastSeq)
        assertEquals(1600L, nearGaps[0].droppedSamples)

        val farGaps = mutableListOf<GapEvent>()
        val farChunks = drainAll(queue, PcmTapDirection.FAR, farGaps)
        assertEquals(expectedValues(10000, 3200), flatten(farChunks))
        assertTrue(farGaps.isEmpty())
        assertEquals(0L, queue.leg(PcmTapDirection.FAR).telemetry().mutedSkippedSamples)
    }

    // ------------------------------------------------------------------
    // 6. Pause/resume
    // ------------------------------------------------------------------

    @Test
    fun pauseKeepsBufferedAudioAndReportsOnePauseGapInStreamOrder() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        leg.pause()
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)
        leg.resume()
        produce(queue, PcmTapDirection.NEAR, firstValue = 3200, count = 1600)

        val events = mutableListOf<String>()
        val gaps = mutableListOf<GapEvent>()
        leg.setGapListener { gap ->
            gaps.add(gap)
            events.add("gap:${gap.reason}@${gap.firstSeq}")
        }
        val chunks = mutableListOf<PcmChunk>()
        leg.drainToCallback(PcmChunkSink { chunk ->
            chunks.add(chunk)
            events.add("chunk@${chunk.startSeq}")
        })
        assertEquals(expectedValues(0, 1600) + expectedValues(3200, 1600), flatten(chunks))
        assertEquals(1, gaps.size)
        assertEquals(GapReason.PAUSE, gaps[0].reason)
        assertEquals(1600L, gaps[0].firstSeq)
        assertEquals(3199L, gaps[0].lastSeq)
        assertEquals(1600L, gaps[0].droppedSamples)
        assertEquals(1600L, leg.telemetry().pausedSkippedSamples)
        // The gap sits between the pre-pause chunks and the post-resume chunks.
        val gapIndex = events.indexOfFirst { it.startsWith("gap:") }
        assertTrue("gap event present in $events", gapIndex >= 0)
        assertTrue(events.subList(0, gapIndex).all { it.startsWith("chunk@") })
        assertTrue(events.subList(gapIndex + 1, events.size).all { it.startsWith("chunk@") })
        assertTrue(events[gapIndex + 1].startsWith("chunk@3200"))
    }

    @Test
    fun pauseWithNothingSkippedReportsNoGap() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        leg.pause()
        leg.resume()
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)
        val gaps = mutableListOf<GapEvent>()
        val chunks = drainAll(queue, PcmTapDirection.NEAR, gaps)
        assertTrue(gaps.isEmpty())
        assertEquals(expectedValues(0, 3200), flatten(chunks))
        assertEquals(0L, leg.gapEpoch())
    }

    // ------------------------------------------------------------------
    // 7. Telemetry accounting
    // ------------------------------------------------------------------

    @Test
    fun telemetryAccountingIdentitiesHoldPerLeg() {
        val queue = PcmTapQueue("call")
        // NEAR: normal + pause-skip + mute-skip + normal (no overflow).
        val near = queue.leg(PcmTapDirection.NEAR)
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        near.pause()
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)
        near.resume()
        near.setMuted(true)
        produce(queue, PcmTapDirection.NEAR, firstValue = 3200, count = 1600)
        near.setMuted(false)
        produce(queue, PcmTapDirection.NEAR, firstValue = 4800, count = 1600)
        val nearProduced = 6400L

        // FAR: overflow only.
        val far = queue.leg(PcmTapDirection.FAR)
        produce(queue, PcmTapDirection.FAR, firstValue = 0, count = 32000)
        val farProduced = 32000L

        val nearGaps = mutableListOf<GapEvent>()
        drainAll(queue, PcmTapDirection.NEAR, nearGaps)
        val farGaps = mutableListOf<GapEvent>()
        drainAll(queue, PcmTapDirection.FAR, farGaps)

        fun assertIdentities(
            leg: LegPcmStream,
            produced: Long,
            gaps: List<GapEvent>,
            label: String,
        ) {
            val t = leg.telemetry()
            // Every produced sample is enqueued, pause-skipped or mute-skipped.
            assertEquals(
                "$label enqueued+skipped == produced",
                produced,
                t.enqueuedSamples + t.pausedSkippedSamples + t.mutedSkippedSamples,
            )
            // Every produced sample ends consumed, dropped, still filled or skipped.
            assertEquals(
                "$label consumed+dropped+filled+skipped == produced",
                produced,
                t.consumedSamples + t.droppedSamples + t.filledSamples +
                    t.pausedSkippedSamples + t.mutedSkippedSamples,
            )
            assertEquals("$label filled drained to zero", 0, t.filledSamples)
            assertEquals(
                "$label overflowEvents == overflow gaps",
                gaps.count { it.reason == GapReason.OVERFLOW }.toLong(),
                t.overflowEvents,
            )
            assertEquals("$label gapEpoch == gaps", gaps.size.toLong(), t.gapEpoch)
            assertEquals("$label gapEpoch()", t.gapEpoch, leg.gapEpoch())
        }
        assertIdentities(near, nearProduced, nearGaps, "NEAR")
        assertIdentities(far, farProduced, farGaps, "FAR")
        assertEquals(setOf(GapReason.PAUSE, GapReason.MUTE), nearGaps.map { it.reason }.toSet())
    }

    // ------------------------------------------------------------------
    // 8. drainToWriter: exact stream, closeForGap ordering, backpressure, close
    // ------------------------------------------------------------------

    @Test
    fun drainToWriterExactStreamGapOrderingBackpressureAndCallEnd() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        leg.pause()
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)
        leg.resume()
        produce(queue, PcmTapDirection.NEAR, firstValue = 3200, count = 1600)

        val writer = FakeWriter()
        writer.accepting = false
        val first = leg.drainToWriter(writer)
        assertTrue("backpressured", first.backpressured)
        assertEquals(0, first.samplesDrained)
        assertEquals(0, first.gapsDelivered)
        assertTrue(writer.samples.isEmpty())
        // Nothing lost: the unwritten audio still counts as filled.
        assertEquals(3200, leg.telemetry().filledSamples)
        assertEquals(0L, leg.telemetry().consumedSamples)

        writer.accepting = true
        var result = leg.drainToWriter(writer)
        while (result.samplesDrained > 0) {
            result = leg.drainToWriter(writer)
        }
        assertFalse(result.backpressured)
        assertEquals(
            expectedValues(0, 1600) + expectedValues(3200, 1600),
            writer.samples,
        )
        assertEquals(1, writer.gaps.size)
        assertEquals(GapReason.PAUSE, writer.gaps[0].reason)
        assertEquals(1600L, writer.gaps[0].firstSeq)
        assertEquals(3199L, writer.gaps[0].lastSeq)
        // closeForGap after the pre-gap writes, before the first post-gap write.
        val gapEventIndex = writer.events.indexOfFirst { it.startsWith("GAP:") }
        assertTrue("gap in event log ${writer.events}", gapEventIndex > 0)
        assertTrue(writer.events.subList(gapEventIndex + 1, writer.events.size).all { it.startsWith("W:3200") || it.startsWith("W:4") })
        assertEquals(0, writer.callEndCount)

        queue.close()
        assertTrue(leg.isClosed())
        assertEquals(1, writer.callEndCount)
        // A later drain to the same writer must not repeat closeForCallEnd.
        leg.drainToWriter(writer)
        assertEquals(1, writer.callEndCount)
        assertEquals(1, writer.events.count { it == "END" })
    }

    @Test
    fun drainToWriterAfterCloseDeliversBacklogThenCloseForCallEndOnce() {
        val queue = PcmTapQueue("call")
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        queue.close()
        // Producer frames after close are dropped.
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)

        val writer = FakeWriter()
        var result = queue.leg(PcmTapDirection.NEAR).drainToWriter(writer)
        while (result.samplesDrained > 0) {
            result = queue.leg(PcmTapDirection.NEAR).drainToWriter(writer)
        }
        assertEquals(expectedValues(0, 1600), writer.samples)
        assertEquals(1, writer.callEndCount)
        queue.leg(PcmTapDirection.NEAR).drainToWriter(writer)
        assertEquals(1, writer.callEndCount)
        assertTrue(queue.leg(PcmTapDirection.NEAR).isClosed())
        assertTrue(queue.leg(PcmTapDirection.FAR).isClosed())
    }

    // ------------------------------------------------------------------
    // 9. Generation
    // ------------------------------------------------------------------

    @Test
    fun generationIsCapturedAtQueueAndReadOncePerDrainPass() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        assertEquals(0L, queue.generation())
        queue.setGeneration(7L)
        assertEquals(7L, queue.generation())
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 4096)

        val firstPass = mutableListOf<PcmChunk>()
        leg.drainToCallback(PcmChunkSink { chunk ->
            firstPass.add(chunk)
            // Changing the generation mid-pass must not affect this pass.
            queue.setGeneration(99L)
        })
        assertTrue(firstPass.isNotEmpty())
        assertTrue(firstPass.all { it.generation == 7L })

        produce(queue, PcmTapDirection.NEAR, firstValue = 4096, count = 1600)
        val secondPass = drainAll(queue, PcmTapDirection.NEAR)
        assertTrue(secondPass.isNotEmpty())
        assertTrue(secondPass.all { it.generation == 99L })
    }

    // ------------------------------------------------------------------
    // Capture timestamps (bounded, block-interpolated)
    // ------------------------------------------------------------------

    @Test
    fun capturedAtMsTracksEnqueueClockWithin20ms() {
        var nowMs = 1000L
        val queue = PcmTapQueue("call", nowMs = { nowMs })
        var produced = 0
        while (produced < 3200) {
            nowMs = 1000L + (produced / 160) * 10L
            produce(queue, PcmTapDirection.NEAR, firstValue = produced, count = 160)
            produced += 160
        }
        val chunks = drainAll(queue, PcmTapDirection.NEAR)
        assertEquals(1000L, chunks[0].capturedAtMs)
        // 16 samples per ms at 16 kHz: chunk 1 starts at seq 1024 -> +64 ms.
        assertEquals(1024L, chunks[1].startSeq)
        assertEquals(1064L, chunks[1].capturedAtMs)
        for (chunk in chunks) {
            val expected = 1000L + chunk.startSeq / 16L
            assertTrue(
                "chunk@${chunk.startSeq} captured ${chunk.capturedAtMs} vs expected $expected",
                kotlin.math.abs(chunk.capturedAtMs - expected) <= 20L,
            )
        }
    }

    // ------------------------------------------------------------------
    // maxChunks cap and native-rate resampling on drain
    // ------------------------------------------------------------------

    @Test
    fun drainToCallbackRespectsMaxChunks() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 4096)
        val chunks = mutableListOf<PcmChunk>()
        val first = leg.drainToCallback(PcmChunkSink { chunks.add(it) }, maxChunks = 2)
        assertEquals(2, first.chunksDelivered)
        assertEquals(2048, first.samplesDrained)
        assertEquals(2048, leg.telemetry().filledSamples)
        val second = leg.drainToCallback(PcmChunkSink { chunks.add(it) }, maxChunks = 2)
        assertEquals(2, second.chunksDelivered)
        assertEquals(expectedValues(0, 4096), flatten(chunks))
    }

    @Test
    fun queueResamples8kAnd48kTo16kOnDrain() {
        // 8 kHz in: 8000 native samples -> 16000 output samples; startSeq is
        // native-rate, so chunk 2 starts at native seq 512.
        val queue8 = PcmTapQueue("call")
        val sine8 = ShortArray(8000) { i ->
            (sin(2.0 * PI * 1000.0 * i / 8000.0) * 10000).toInt().toShort()
        }
        produceSamples(queue8, PcmTapDirection.NEAR, sine8, rateHz = 8000)
        val chunks8 = drainAll(queue8, PcmTapDirection.NEAR)
        assertEquals(16000, flatten(chunks8).size)
        assertEquals(0L, chunks8[0].startSeq)
        assertEquals(512L, chunks8[1].startSeq)

        // 48 kHz in: 48000 native samples -> 16000 output samples; chunk 2
        // starts at native seq 3072.
        val queue48 = PcmTapQueue("call")
        val sine48 = ShortArray(48000) { i ->
            (sin(2.0 * PI * 1000.0 * i / 48000.0) * 10000).toInt().toShort()
        }
        produceSamples(queue48, PcmTapDirection.NEAR, sine48, rateHz = 48000)
        val chunks48 = drainAll(queue48, PcmTapDirection.NEAR)
        assertEquals(16000, flatten(chunks48).size)
        assertEquals(3072L, chunks48[1].startSeq)
        assertEquals(48000L, queue48.leg(PcmTapDirection.NEAR).telemetry().consumedSamples)
    }

    @Test
    fun framesForWrongCallKeyAreDropped() {
        val queue = PcmTapQueue("call")
        queue.onPcmFrames("other-call", PcmTapDirection.NEAR, ShortArray(160) { 1 }, 16000)
        val telemetry = queue.leg(PcmTapDirection.NEAR).telemetry()
        assertEquals(0L, telemetry.enqueuedSamples)
        assertEquals(0, telemetry.filledSamples)
    }

    // ------------------------------------------------------------------
    // 10. Concurrency stress (bounded, deterministic-ish)
    // ------------------------------------------------------------------

    @Test
    fun concurrencyStressProducerConsumerAccountingAndSequence() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        val gaps = mutableListOf<GapEvent>()
        leg.setGapListener { gaps.add(it) }
        val chunks = mutableListOf<PcmChunk>()
        val producerError = AtomicReference<Throwable?>(null)
        val consumerError = AtomicReference<Throwable?>(null)
        val producerDone = AtomicBoolean(false)
        val totalProduced = 30000

        val producer = Thread {
            try {
                produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = totalProduced)
            } catch (t: Throwable) {
                producerError.set(t)
            } finally {
                producerDone.set(true)
            }
        }
        val consumer = Thread {
            try {
                val deadline = System.nanoTime() + 4_000_000_000L
                while (System.nanoTime() < deadline) {
                    leg.drainToCallback(PcmChunkSink { chunk ->
                        // Each chunk internally consistent and untorn: at
                        // 16 kHz passthrough sample j must equal its seq.
                        assertEquals(chunk.samples.size, chunk.sampleCount)
                        for (j in chunk.samples.indices) {
                            assertEquals(
                                (chunk.startSeq + j).toShort(),
                                chunk.samples[j],
                            )
                        }
                        chunks.add(chunk)
                    })
                    if (producerDone.get() && leg.telemetry().filledSamples == 0) break
                    Thread.yield()
                }
            } catch (t: Throwable) {
                consumerError.set(t)
            }
        }
        producer.start()
        consumer.start()
        producer.join(4000)
        consumer.join(4000)
        assertFalse("producer thread stuck", producer.isAlive)
        assertFalse("consumer thread stuck", consumer.isAlive)
        assertNull("producer error: ${producerError.get()}", producerError.get())
        assertNull("consumer error: ${consumerError.get()}", consumerError.get())

        val telemetry = leg.telemetry()
        assertEquals(totalProduced.toLong(), telemetry.enqueuedSamples)
        assertEquals(
            "consumed + dropped + still-queued == produced",
            totalProduced.toLong(),
            telemetry.consumedSamples + telemetry.droppedSamples + telemetry.filledSamples,
        )
        assertEquals(0, telemetry.filledSamples)
        assertEquals(telemetry.consumedSamples, flatten(chunks).size.toLong())
        // Delivered sequence numbers strictly increase across chunks.
        for (i in 1 until chunks.size) {
            assertTrue(
                "chunk startSeq strictly increasing at $i: ${chunks[i - 1].startSeq} -> ${chunks[i].startSeq}",
                chunks[i].startSeq > chunks[i - 1].startSeq,
            )
        }
        // All loss is accounted by delivered overflow gaps.
        assertEquals(
            telemetry.droppedSamples,
            gaps.filter { it.reason == GapReason.OVERFLOW }.sumOf { it.droppedSamples },
        )
        assertEquals(gaps.size.toLong(), leg.gapEpoch())
        assertEquals(gaps.size.toLong(), telemetry.overflowEvents)
        assertTrue(chunks.isNotEmpty())
    }

    @Test
    fun singleFrameLargerThanCapacityKeepsNewestSamples() {
        val queue = PcmTapQueue("call")
        queue.onPcmFrames(
            "call",
            PcmTapDirection.NEAR,
            ShortArray(32000) { it.toShort() },
            16000,
        )
        val gaps = mutableListOf<GapEvent>()
        val chunks = drainAll(queue, PcmTapDirection.NEAR, gaps)
        assertEquals(1, gaps.size)
        assertEquals(GapReason.OVERFLOW, gaps[0].reason)
        assertEquals(8000L, gaps[0].droppedSamples)
        assertEquals(0L, gaps[0].firstSeq)
        assertEquals(7999L, gaps[0].lastSeq)
        assertEquals(expectedValues(8000, 24000), flatten(chunks))
        assertEquals(8000L, chunks.first().startSeq)
    }

    @Test
    fun drainWhilePausedDeliversBufferedAudioAndGapArrivesAfterResume() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 1600)
        leg.pause()
        produce(queue, PcmTapDirection.NEAR, firstValue = 1600, count = 1600)
        val firstGaps = mutableListOf<GapEvent>()
        val firstChunks = drainAll(queue, PcmTapDirection.NEAR, firstGaps)
        assertEquals(expectedValues(0, 1600), flatten(firstChunks))
        assertTrue("no PAUSE gap before resume", firstGaps.isEmpty())

        leg.resume()
        produce(queue, PcmTapDirection.NEAR, firstValue = 3200, count = 1600)
        val secondGaps = mutableListOf<GapEvent>()
        val secondChunks = drainAll(queue, PcmTapDirection.NEAR, secondGaps)
        assertEquals(1, secondGaps.size)
        assertEquals(GapReason.PAUSE, secondGaps[0].reason)
        assertEquals(1600L, secondGaps[0].firstSeq)
        assertEquals(expectedValues(3200, 1600), flatten(secondChunks))
    }

    @Test
    fun drainToWriterPartialWritesThenBackpressureRetryLosesNothing() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.NEAR)
        produce(queue, PcmTapDirection.NEAR, firstValue = 0, count = 4096)
        val writer = FakeWriter()
        writer.maxPerWrite = 10
        writer.writesBeforeBlock = 3
        val first = leg.drainToWriter(writer)
        assertTrue(first.backpressured)
        assertEquals(30, first.samplesDrained)
        assertEquals(4096, leg.telemetry().filledSamples)

        writer.maxPerWrite = 777
        writer.writesBeforeBlock = Int.MAX_VALUE
        var result = leg.drainToWriter(writer)
        while (result.samplesDrained > 0) {
            result = leg.drainToWriter(writer)
        }
        assertEquals(expectedValues(0, 4096), writer.samples)
        queue.close()
        assertEquals(1, writer.callEndCount)
    }

    @Test
    fun drainOfEmptyLegIsZeroResult() {
        val queue = PcmTapQueue("call")
        val leg = queue.leg(PcmTapDirection.FAR)
        val result = leg.drainToCallback(PcmChunkSink { fail("no chunk expected") })
        assertEquals(0, result.samplesDrained)
        assertEquals(0, result.chunksDelivered)
        assertEquals(0, result.gapsDelivered)
        assertFalse(result.backpressured)
        assertEquals(0L, leg.gapEpoch())
    }

    // ------------------------------------------------------------------
    // Native staging-ring overflow injection (#834 G1)
    // ------------------------------------------------------------------

    @Test
    fun tapGapInjectsOneOverflowGapAfterTheStagedAudio() {
        val queue = PcmTapQueue("call")
        produce(queue, PcmTapDirection.NEAR, 0, 320)
        // A native ring below the queue overflowed: 480 samples lost at 8 kHz.
        queue.tapGap("call", PcmTapDirection.NEAR, 480, 8000)
        assertEquals(1L, queue.leg(PcmTapDirection.NEAR).gapEpoch())

        val gaps = mutableListOf<GapEvent>()
        val chunks = drainAll(queue, PcmTapDirection.NEAR, gaps)
        // Pre-gap audio is delivered first, then exactly one gap.
        assertEquals(320, chunks.sumOf { it.sampleCount })
        val gap = gaps.single()
        assertEquals(GapReason.OVERFLOW, gap.reason)
        assertEquals(PcmTapDirection.NEAR, gap.direction)
        assertEquals(480L, gap.droppedSamples)
        assertEquals(60L, gap.droppedMs) // 480 samples at 8 kHz
        assertEquals(8000, gap.sampleRateHz)
        // FAR is untouched by a NEAR gap, and a foreign call key is ignored.
        assertEquals(0L, queue.leg(PcmTapDirection.FAR).gapEpoch())
        queue.tapGap("other-call", PcmTapDirection.NEAR, 160, 8000)
        assertEquals(1L, queue.leg(PcmTapDirection.NEAR).gapEpoch())
    }
}
