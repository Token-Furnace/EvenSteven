package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cold-model-load behaviour of [LegDecoderCore] (#834 S20 defect B): while the
 * Moonshine model is still loading (`decoder.isReady() == false`) the leg must
 * keep pre-roll audio instead of letting the bounded queue eat the first
 * seconds of the call, and the loss that still happens must surface as exactly
 * one `startup_overflow` gap instead of a silent swallow.
 *
 * Written against the INTENDED API: [MoonshineDecoder.isReady] (default true,
 * controllable fake below) and [MoonshineConfig.preRollCapacityMs].
 */
class LegDecoderCoreSlowLoadSeatTest {

    private val clock = FakeClock()
    private val decoder = SlowLoadFakeDecoder(clock, ready = false)
    private val sink = FeedProbeSink { decoder.feeds }
    private val chunks = ChunkBuilder()
    private var config = MoonshineConfig()
    private var core = newCore()

    private fun newCore(): LegDecoderCore =
        LegDecoderCore(PcmTapDirection.NEAR, sink, decoder, config, clock::read)

    private fun step(n: Int = 1) {
        repeat(n) { core.step() }
    }

    /** Steps until [predicate] holds or [max] steps ran; returns the steps used. */
    private fun stepUntil(max: Int = 2000, predicate: () -> Boolean): Int {
        var used = 0
        while (used < max && !predicate()) {
            core.step()
            used++
        }
        return used
    }

    /** Pushes [count] distinguishable speech chunks tagged by their index. */
    private fun pushTagged(count: Int) {
        repeat(count) { i -> core.pushPcm(chunks.chunk(amplitude = 3000 + i)) }
    }

    private fun push(n: Int, silence: Boolean = false, amplitude: Int = 10_000) {
        repeat(n) { core.pushPcm(chunks.chunk(amplitude = amplitude, silence = silence)) }
    }

    private fun startupGaps() = sink.gaps.count { it == "startup_overflow" }
    private fun keepUpGaps() = sink.gaps.count { it == "keep_up" }

    // ------------------------------------------------------------------
    // 1. slowed load: nothing lost, everything decoded in order once ready
    // ------------------------------------------------------------------

    @Test
    fun framesDuringSlowedLoadAreAllDecodedInOrderOnceReady() {
        core.start()
        val pushed = 125 // 10 s at 80 ms per chunk
        pushTagged(pushed)

        // While the model is still loading the core must not touch the queue.
        assertFalse("step while not ready must not consume", core.step())
        assertEquals("no chunk consumed while not ready", pushed, core.queueSize())
        assertEquals("no audio reaches the decoder while not ready", 0, decoder.feeds)
        assertEquals("no stream opened while not ready", 0, decoder.createCount)

        clock.advance(5_000) // the load is still going
        assertFalse("still not ready", core.step())
        assertEquals(pushed, core.queueSize())
        assertEquals(0, decoder.feeds)

        decoder.ready = true
        stepUntil { decoder.feeds == pushed }
        assertEquals("every pushed chunk fed exactly once", pushed, decoder.feeds)
        assertEquals(
            "fed sample order is the push order, nothing reordered or duplicated",
            (3000 until 3000 + pushed).toList(),
            decoder.fedTags(),
        )
        assertEquals(pushed.toLong() * 1280, decoder.fedSamples)
        assertEquals("nothing evicted while the load fit the pre-roll", 0L, core.droppedSampleCount())
    }

    // ------------------------------------------------------------------
    // 2. load outlasts steady capacity: exact retention, one startup gap
    // ------------------------------------------------------------------

    @Test
    fun noSilentLossWhenLoadOutlastsSteadyCapacity() {
        core.start()
        // Arithmetic (defined in the test): steady capacity 50 chunks, pre-roll
        // preRollCapacityMs = 20 s = 250 chunks on top -> 300 chunks retained.
        val steady = config.queueCapacityChunks
        val preRollChunks = (config.preRollCapacityMs / config.chunkMs).toInt()
        val retainable = steady + preRollChunks // 300
        val pushed = 312 // ~25 s of audio, more than steady + pre-roll can hold
        pushTagged(pushed)

        val evictedChunks = pushed - retainable // 12
        val evictedSamples = evictedChunks.toLong() * 1280 // 15_360 samples
        assertEquals(
            "exact evicted sample count kept by the queue counters",
            evictedSamples,
            core.droppedSampleCount(),
        )

        decoder.ready = true
        // Exactly one startup_overflow gap, before the first retained chunk is fed.
        stepUntil { sink.gaps.isNotEmpty() }
        assertEquals("startup_overflow", sink.gaps[0])
        assertEquals(
            "the gap is emitted before the first retained chunk is fed",
            0,
            sink.feedsAtGaps.firstOrNull() ?: -1,
        )
        stepUntil { decoder.feeds == retainable }
        assertEquals("exact number of retained chunks", retainable, decoder.feeds)
        assertEquals(
            "retained chunks are the newest ones, decoded oldest-first in order",
            (3000 + evictedChunks until 3000 + pushed).toList(),
            decoder.fedTags(),
        )
        assertEquals("exactly one startup_overflow gap", 1, startupGaps())
        assertEquals("no keep_up gap for the startup loss itself", 0, keepUpGaps())
    }

    // ------------------------------------------------------------------
    // 3. load fits the pre-roll: no startup gap at all
    // ------------------------------------------------------------------

    @Test
    fun noGapWhenLoadFitsPreRoll() {
        core.start()
        pushTagged(125) // 10 s, fits steady + pre-roll
        decoder.ready = true
        stepUntil { decoder.feeds == 125 }
        assertTrue(
            "no startup_overflow gap when nothing was evicted",
            sink.gaps.none { it == "startup_overflow" },
        )
        assertEquals(125, decoder.feeds)
    }

    // ------------------------------------------------------------------
    // 4. steady-state keep-up detection after the backlog is drained
    // ------------------------------------------------------------------

    @Test
    fun existingBehaviourAfterBacklog() {
        core.start()
        pushTagged(312) // startup overflow while not ready
        decoder.ready = true
        val retainable = config.queueCapacityChunks + (config.preRollCapacityMs / config.chunkMs).toInt()
        stepUntil { decoder.feeds == retainable } // drain the retained backlog
        assertEquals(0, core.queueSize())

        // Steady state again: an overflow must still produce keep_up exactly once.
        push(72) // 22 chunks evicted while the decoder did not run
        step()
        assertEquals("startup gap still exactly one", 1, startupGaps())
        assertEquals("steady overflow keep_up gap exactly once", 1, keepUpGaps())
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
    }

    // ------------------------------------------------------------------
    // sink that records the decoder feed count at every gap
    // ------------------------------------------------------------------

    class FeedProbeSink(private val feedsNow: () -> Int) : CaptionSink {
        val gaps = mutableListOf<String>()
        val feedsAtGaps = mutableListOf<Int>()

        override fun onPartial(key: CaptionKey, text: String) {}
        override fun onFinal(key: CaptionKey, text: String) {}
        override fun onGap(key: CaptionKey, category: String) {
            gaps.add(category)
            feedsAtGaps.add(feedsNow())
        }
    }

    // ------------------------------------------------------------------
    // fake decoder with a controllable isReady flag and feed-order recording
    // ------------------------------------------------------------------

    class SlowLoadFakeDecoder(
        private val clock: FakeClock,
        ready: Boolean = false,
    ) : MoonshineDecoder {

        var ready = ready
        var listener: ((MoonshineEvent) -> Unit)? = null
        var createCount = 0
        var startCount = 0
        var stopCount = 0
        var freeCount = 0
        var feeds = 0
        var fedSamples = 0L
        private val fed = ArrayList<Int>()

        var costPerFeedMs: Long = 0L
        var script: (SlowLoadFakeDecoder, ShortArray) -> Unit = { _, _ -> }

        override fun isReady(): Boolean = ready

        override fun setEventListener(listener: (MoonshineEvent) -> Unit) {
            this.listener = listener
        }

        override fun createStream(): Int {
            createCount++
            return HANDLE
        }

        override fun startStream(handle: Int) {
            startCount++
        }

        override fun stopStream(handle: Int) {
            stopCount++
        }

        override fun freeStream(handle: Int) {
            freeCount++
        }

        override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {
            feeds++
            fedSamples += pcm16.size
            fed.add(pcm16.firstOrNull()?.toInt() ?: 0)
            if (costPerFeedMs > 0) clock.advance(costPerFeedMs)
            script(this, pcm16)
        }

        fun fedTags(): List<Int> = fed.toList()

        companion object {
            const val HANDLE = 7
        }
    }
}
