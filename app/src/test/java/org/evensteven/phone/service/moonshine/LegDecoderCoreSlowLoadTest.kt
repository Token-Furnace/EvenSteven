package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834 defect B: the first ~13 s of a call were lost on the S20.
 *
 * Root cause pinned here: while the Moonshine model loads, the decoder thread
 * used to block inside `createStream()` (native `awaitLoaded`). The leg input
 * queue kept its steady 1.44 s bound, so everything after it was evicted, and
 * the first post-load step swallowed the overflow counters - the loss was
 * SILENT. These tests drive a fake slow-loading decoder with the fake clock:
 * retained audio must be decoded in order, and any eviction must surface as
 * exactly one `startup_overflow` gap.
 */
class LegDecoderCoreSlowLoadTest {

    private val clock = FakeClock()
    private val sink = RecordingCaptionSink()
    private val decoder = FakeMoonshineDecoder(clock)
    private val chunks = ChunkBuilder()
    private var config = MoonshineConfig()
    private val core = LegDecoderCore(PcmTapDirection.NEAR, sink, decoder, config, clock::read)

    private fun push(n: Int, firstAmplitude: Int = 1_000) {
        repeat(n) { i -> core.pushPcm(chunks.chunk(amplitude = firstAmplitude + i)) }
    }

    private fun drainAll(max: Int = 2_000) {
        var guard = 0
        while (guard++ < max && core.step()) { /* consume */ }
    }

    @Test
    fun framesDuringSlowedLoadAreAllDecodedInOrderOnceReady() {
        core.start()
        decoder.ready = false
        push(125) // 10 s at 80 ms per chunk
        repeat(50) { core.step() }
        assertEquals("nothing is fed while the model loads", 0, decoder.feeds)
        assertEquals("nothing is discarded while the model loads", 0L, core.chunksDiscarded)

        clock.advance(5_000)
        decoder.ready = true
        drainAll()

        assertEquals("all 10 s are decoded", 125, decoder.feeds)
        assertEquals(
            "decoded in arrival order",
            (1_000 until 1_125).toList(),
            decoder.fedFirstValues,
        )
        assertTrue("no gap when the load fits the pre-roll", sink.gaps.none { it.category == "startup_overflow" })
    }

    @Test
    fun noSilentLossWhenLoadOutlastsSteadyCapacity() {
        core.start()
        decoder.ready = false
        val pushed = 375 // 30 s
        push(pushed)
        // Pre-roll = steady 50 + 20 s / 80 ms = 300 chunks retained, rest evicted.
        val preRollChunks = config.queueCapacityChunks + (config.preRollCapacityMs / config.chunkMs).toInt()
        val evictedChunks = pushed - preRollChunks

        clock.advance(13_000)
        decoder.ready = true
        drainAll()

        assertEquals("retained backlog decoded", preRollChunks, decoder.feeds)
        assertEquals(
            "exactly one gap for the pre-roll eviction",
            1,
            sink.gaps.count { it.category == "startup_overflow" },
        )
        assertEquals("evicted audio is accounted, not silently gone", evictedChunks * 1280L, core.droppedSampleCount())
        assertEquals(
            "the first decoded chunk is the oldest retained one",
            1_000 + evictedChunks,
            decoder.fedFirstValues.first(),
        )
        assertEquals("order preserved over the backlog", decoder.fedFirstValues, decoder.fedFirstValues.sorted())
    }

    @Test
    fun noGapWhenLoadFitsPreRoll() {
        core.start()
        decoder.ready = false
        push(125)
        clock.advance(3_000)
        decoder.ready = true
        drainAll()
        assertEquals(125, decoder.feeds)
        assertTrue(sink.gaps.none { it.category == "startup_overflow" })
    }

    @Test
    fun existingOverflowBehaviourAfterBacklogIsNotSwallowed() {
        core.start()
        decoder.ready = false
        push(375)
        clock.advance(13_000)
        decoder.ready = true
        drainAll()
        assertEquals(1, sink.gaps.count { it.category == "startup_overflow" })

        // Steady state again: a burst of 72 chunks against the 50-chunk bound
        // must still produce the keep-up detection exactly once.
        push(72, firstAmplitude = 5_000)
        core.step()
        assertEquals(1, sink.gaps.count { it.category == "keep_up" })
        assertFalse("detector not left in a swallowed baseline", sink.gaps.isEmpty())
    }
}
