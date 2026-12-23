package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834: what may count as evidence that a paused leg can go on, and what may
 * never be spliced. Written by Codex against the older core; the waits follow
 * the growing probe interval here.
 */
class LegDecoderCoreProbeEvidenceTest {

    private val config = MoonshineConfig()

    // ------------------------------------------------------------------
    // Harness
    // ------------------------------------------------------------------

    private class Harness {
        val clock = FakeClock()
        val decoder = ProbeFaultDecoder(clock)
        val sink = RecordingCaptionSink()
        val chunks = ChunkBuilder()
        val config = MoonshineConfig()
        val core = LegDecoderCore(PcmTapDirection.NEAR, sink, decoder, config, clock::read)
        private var nextPushMs = 0L

        fun push(n: Int, amplitude: Int = 10_000, samples: Int = 1280, silence: Boolean = false) {
            repeat(n) {
                core.pushPcm(chunks.chunk(amplitude = amplitude, samples = samples, silence = silence))
            }
        }

        fun step(n: Int = 1) {
            repeat(n) { core.step() }
        }

        /**
         * Pauses the leg deterministically: 60 speech chunks against the
         * 50-chunk steady queue evict 10 speech chunks, so the overflow-rate
         * trigger pauses the leg on the first decoded chunk.
         */
        fun pauseByOverload() {
            decoder.ready = true
            core.start()
            decoder.costPerFeedMs = 160
            core.step() // opens the stream and baselines the overflow counters
            push(60)
            step()
            assertEquals(
                "overload must still pause",
                LegDecoderCore.PauseState.PAUSED,
                core.pauseState(),
            )
            decoder.costPerFeedMs = 20 // a good probe measures RTF 0.25
        }

        /** Runs one complete good probe after the probe interval. */
        fun goodProbe(amplitude: Int = 10_000) {
            clock.advance(core.probeWaitMs())
            push(config.probeChunks, amplitude = amplitude)
            step(config.probeChunks)
        }

        fun keepUpGaps(): Int = sink.gaps.count { it.category == "keep_up" }
    }

    /**
     * Deterministic decoder with injectable analysis failures and stream
     * lifecycle events. Records every chunk it was asked to analyse.
     */
    private class ProbeFaultDecoder(private val clock: FakeClock) : MoonshineDecoder {
        var listener: ((MoonshineEvent) -> Unit)? = null
        var ready = true
        var costPerFeedMs = 0L
        var failCreateStreamTimes = 0
        var createAttempts = 0
        var startCount = 0
        var feeds = 0
        val fedChunks = mutableListOf<ShortArray>()
        var failAddAudio: (Int) -> Boolean = { false }
        var emitErrorOnAddAudio: (Int) -> Boolean = { false }
        var onStartStream: () -> Unit = {}

        override fun setEventListener(listener: (MoonshineEvent) -> Unit) {
            this.listener = listener
        }

        override fun isReady(): Boolean = ready

        override fun createStream(): Int {
            createAttempts++
            if (failCreateStreamTimes > 0) {
                failCreateStreamTimes--
                throw IllegalStateException("createStream failed")
            }
            return HANDLE
        }

        override fun startStream(handle: Int) {
            startCount++
            onStartStream()
        }

        override fun stopStream(handle: Int) {}

        override fun freeStream(handle: Int) {}

        override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {
            feeds++
            fedChunks.add(pcm16.copyOf())
            if (failAddAudio(feeds)) throw IllegalStateException("analysis failed partway")
            if (emitErrorOnAddAudio(feeds)) {
                listener?.invoke(MoonshineEvent.Error("analysis error"))
            }
            if (costPerFeedMs > 0) clock.advance(costPerFeedMs)
        }

        companion object {
            const val HANDLE = 7
        }
    }

    // ------------------------------------------------------------------
    // 1. Generation change while a probe is being assembled
    // ------------------------------------------------------------------

    @Test
    fun generationChangeDropsBufferedProbeAudioAndResetsStreak() {
        val h = Harness()
        h.pauseByOverload()
        h.goodProbe()
        h.goodProbe()
        assertEquals(LegDecoderCore.PauseState.PAUSED, h.core.pauseState())

        // Start a third probe with old-generation audio (5 of 8 chunks).
        h.clock.advance(config.probeIntervalMs)
        h.push(5, amplitude = 1_111)
        h.step(5)
        h.decoder.fedChunks.clear()

        // New generation: the buffered old audio must be discarded and the
        // two good probes must not count after the discontinuity.
        h.chunks.generation = 2L
        h.push(config.probeChunks, amplitude = 2_222)
        h.step(config.probeChunks)

        assertTrue(
            "probe must not replay old-generation buffered chunks",
            h.decoder.fedChunks.isNotEmpty() &&
                h.decoder.fedChunks.all { c -> c.all { it.toInt() == 2_222 } },
        )
        assertEquals(
            "one fresh good probe after a generation change is not enough",
            LegDecoderCore.PauseState.PAUSED,
            h.core.pauseState(),
        )

        // Two more fresh good probes complete the streak and resume.
        h.goodProbe(amplitude = 2_222)
        assertEquals(LegDecoderCore.PauseState.PAUSED, h.core.pauseState())
        h.goodProbe(amplitude = 2_222)
        assertEquals(LegDecoderCore.PauseState.RESUMING, h.core.pauseState())
    }

    // ------------------------------------------------------------------
    // 2. Capture jumps (forward and backward) while PAUSED
    // ------------------------------------------------------------------

    @Test
    fun forwardCaptureJumpDropsBufferedProbeAudioAndResetsStreak() {
        val h = Harness()
        h.pauseByOverload()
        h.goodProbe()
        h.goodProbe()

        h.clock.advance(config.probeIntervalMs)
        h.push(5, amplitude = 1_111)
        h.step(5)
        h.decoder.fedChunks.clear()

        h.chunks.capturedAtMs += 500 // the seam skipped audio
        h.push(config.probeChunks, amplitude = 2_222)
        h.step(config.probeChunks)

        assertTrue(
            "probe must not replay audio from before the capture jump",
            h.decoder.fedChunks.isNotEmpty() &&
                h.decoder.fedChunks.all { c -> c.all { it.toInt() == 2_222 } },
        )
        assertEquals(
            "fresh evidence is required after a capture jump",
            LegDecoderCore.PauseState.PAUSED,
            h.core.pauseState(),
        )
        h.goodProbe(amplitude = 2_222)
        assertEquals(LegDecoderCore.PauseState.PAUSED, h.core.pauseState())
        h.goodProbe(amplitude = 2_222)
        assertEquals(LegDecoderCore.PauseState.RESUMING, h.core.pauseState())
    }

    @Test
    fun backwardCaptureJumpDropsBufferedProbeAudioAndResetsStreak() {
        val h = Harness()
        h.pauseByOverload()
        h.goodProbe()
        h.goodProbe()

        h.clock.advance(config.probeIntervalMs)
        h.push(5, amplitude = 1_111)
        h.step(5)
        h.decoder.fedChunks.clear()

        // A capture timestamp that jumps backwards must also be a discontinuity.
        h.chunks.capturedAtMs -= 500
        h.push(config.probeChunks, amplitude = 2_222)
        h.step(config.probeChunks)

        assertTrue(
            "probe must not replay audio from before a backward capture jump",
            h.decoder.fedChunks.isNotEmpty() &&
                h.decoder.fedChunks.all { c -> c.all { it.toInt() == 2_222 } },
        )
        assertEquals(
            "fresh evidence is required after a backward capture jump",
            LegDecoderCore.PauseState.PAUSED,
            h.core.pauseState(),
        )
    }

    /** Dropped good probes are no sign of a slow phone, but the grown wait is not forgotten either. */
    @Test
    fun aCaptureJumpNeitherUsesUpNorForgetsTheGrownWait() {
        val h = Harness()
        h.pauseByOverload()
        h.decoder.costPerFeedMs = 160
        h.goodProbe() // too slow: wait 6 s
        h.goodProbe() // too slow: wait 12 s
        assertEquals(12_000L, h.core.probeWaitMs())
        h.decoder.costPerFeedMs = 20
        h.goodProbe()

        h.chunks.capturedAtMs += 500
        h.push(1)
        h.step()
        assertEquals(config.probeIntervalMs, h.core.probeWaitMs())

        h.decoder.costPerFeedMs = 160
        h.goodProbe()
        assertEquals(24_000L, h.core.probeWaitMs())
    }

    // ------------------------------------------------------------------
    // 3. Probe analysis fails partway through
    // ------------------------------------------------------------------

    @Test
    fun midProbeAnalysisExceptionIsFailureAndRequiresFreshStreak() {
        val h = Harness()
        h.pauseByOverload()
        h.goodProbe()
        h.goodProbe()
        val gapsBefore = h.sink.gaps.size
        val probesBefore = h.core.probesRun

        // Fail on the second chunk of the next probe.
        val failAt = h.decoder.feeds + 2
        h.decoder.failAddAudio = { feed -> feed == failAt }
        h.clock.advance(config.probeIntervalMs)
        h.push(config.probeChunks, amplitude = 3_333)
        h.step(config.probeChunks)

        assertEquals(LegDecoderCore.PauseState.PAUSED, h.core.pauseState())
        assertEquals("the failed probe ran once", probesBefore + 1, h.core.probesRun)
        assertEquals("a failed probe emits no gap of its own", gapsBefore, h.sink.gaps.size)

        // The decoder is healthy again: two probes are fresh after failure, so
        // still paused; the third fresh one resumes.
        h.decoder.failAddAudio = { false }
        h.goodProbe()
        assertEquals(
            "two fresh good probes after a failure are not enough",
            LegDecoderCore.PauseState.PAUSED,
            h.core.pauseState(),
        )
        h.goodProbe()
        assertEquals(LegDecoderCore.PauseState.PAUSED, h.core.pauseState())
        h.goodProbe()
        assertEquals(LegDecoderCore.PauseState.RESUMING, h.core.pauseState())
    }

    @Test
    fun midProbeDecoderErrorEventIsFailureAndSuppressed() {
        val h = Harness()
        h.pauseByOverload()
        h.goodProbe()
        val gapsBefore = h.sink.gaps.size
        val partialsBefore = h.sink.partials.size
        val finalsBefore = h.sink.finals.size

        val errorAt = h.decoder.feeds + 2
        h.decoder.emitErrorOnAddAudio = { feed -> feed == errorAt }
        h.clock.advance(config.probeIntervalMs)
        h.push(config.probeChunks, amplitude = 3_333)
        h.step(config.probeChunks)

        assertEquals(LegDecoderCore.PauseState.PAUSED, h.core.pauseState())
        assertEquals("probe error must not emit a gap", gapsBefore, h.sink.gaps.size)
        assertEquals("probe error must not emit partials", partialsBefore, h.sink.partials.size)
        assertEquals("probe error must not emit finals", finalsBefore, h.sink.finals.size)

        h.decoder.emitErrorOnAddAudio = { false }
        h.goodProbe()
        h.goodProbe()
        assertEquals(
            "the pre-failure good probe is not carried over",
            LegDecoderCore.PauseState.PAUSED,
            h.core.pauseState(),
        )
        h.goodProbe()
        assertEquals(LegDecoderCore.PauseState.RESUMING, h.core.pauseState())
    }

    // ------------------------------------------------------------------
    // 4. Probe event suppression through stream lifecycle
    // ------------------------------------------------------------------

    @Test
    fun eventsFromProbeStreamResetAreSuppressed() {
        val h = Harness()
        h.pauseByOverload()
        h.decoder.fedChunks.clear()
        h.clock.advance(config.probeIntervalMs)

        // First chunk may also reset on the paused seam; let it settle before
        // arming the lifecycle callback so the emitted line below comes from
        // the reset inside runProbe.
        h.push(1)
        h.step(1)
        h.decoder.onStartStream = {
            h.decoder.listener?.invoke(MoonshineEvent.LineStarted(4_242L, "leaked probe line"))
        }
        val startsBefore = h.decoder.startCount
        h.push(config.probeChunks - 1)
        h.step(config.probeChunks - 1)

        assertTrue(
            "runProbe reset the stream through its lifecycle",
            h.decoder.startCount > startsBefore,
        )
        assertFalse(
            "a line emitted by the probe's stream reset must not surface",
            h.sink.partials.any { it.text == "leaked probe line" },
        )
        assertFalse(
            "a final from the probe's stream reset must not surface",
            h.sink.finals.any { it.text == "leaked probe line" },
        )
    }

    // ------------------------------------------------------------------
    // 5. Stale assembly must never be spliced across a discontinuity
    // ------------------------------------------------------------------

    @Test
    fun assemblyIsFlushedAndTaggedAcrossACaptureJump() {
        val h = Harness()
        h.decoder.ready = true
        h.core.start()

        // 640 samples of old audio stay in the assembly buffer.
        h.push(1, amplitude = 1_111, samples = 640)
        // The next audio arrives after a capture jump.
        h.chunks.capturedAtMs += 500
        h.push(1, amplitude = 2_222, samples = 640) // old partial is flushed; new starts
        assertTrue(h.core.step()) // old partial decodes
        assertEquals(1, h.decoder.fedChunks.size)

        h.push(1, amplitude = 2_222, samples = 640) // completes the new block
        assertTrue(h.core.step()) // resets before the new block

        assertEquals(
            listOf(1_111, 2_222),
            h.decoder.fedChunks.map { it[0].toInt() },
        )
        assertEquals(
            listOf(640, 1280),
            h.decoder.fedChunks.map { it.size },
        )
        assertTrue(
            "no fed chunk may mix samples from both sides of the discontinuity",
            h.decoder.fedChunks.all { c -> c.all { it == c[0] } },
        )
        assertTrue(
            "the decoder stream is reset before feeding post-jump audio",
            h.decoder.startCount >= 2,
        )
    }

    @Test
    fun assemblyIsNotSplicedAcrossABackwardJump() {
        val h = Harness()
        h.core.start()
        h.push(1, amplitude = 1_111, samples = 640)
        h.chunks.capturedAtMs -= 500
        h.push(2, amplitude = 2_222, samples = 640)
        h.step(2)
        assertEquals(listOf(640, 1280), h.decoder.fedChunks.map { it.size })
        assertTrue(h.decoder.fedChunks.all { c -> c.all { it == c[0] } })
    }

    // ------------------------------------------------------------------
    // 6. A transient stream-open failure recovers when the decoder is healthy
    // ------------------------------------------------------------------

    /**
     * Codex's core tried once per chunk; ours tries again in the same step
     * before giving up the chunk, so it takes two failures to lose one.
     */
    @Test
    fun transientCreateStreamFailureRecoversWhenDecoderBecomesHealthy() {
        val h = Harness()
        h.decoder.ready = true
        h.decoder.failCreateStreamTimes = 2
        h.decoder.costPerFeedMs = 20
        h.core.start()
        h.push(2)

        assertTrue("first step discards while createStream fails", h.core.step())
        assertEquals(0, h.decoder.feeds)
        assertEquals(2, h.decoder.createAttempts)

        assertTrue("next step retries and decodes when healthy", h.core.step())
        assertEquals(1, h.decoder.feeds)
        assertEquals(3, h.decoder.createAttempts)
    }

    @Test
    fun aSingleCreateStreamFailureLosesNoAudio() {
        val h = Harness()
        h.decoder.failCreateStreamTimes = 1
        h.core.start()
        h.push(2)
        h.step(2)
        assertEquals(2, h.decoder.feeds)
        assertEquals(2, h.decoder.createAttempts)
        assertTrue(h.sink.gaps.isEmpty())
    }

    // ------------------------------------------------------------------
    // 7. A real overload must still pause
    // ------------------------------------------------------------------

    @Test
    fun realOverloadStillPausesAndStaysPausedWithoutFreshGoodProbes() {
        val h = Harness()
        h.pauseByOverload()
        assertEquals(LegDecoderCore.PauseState.PAUSED, h.core.pauseState())
        assertEquals(1, h.keepUpGaps())
        assertTrue(h.sink.pauses.contains(PcmTapDirection.NEAR to true))

        // One good probe alone does not resume from a paused overloaded leg.
        h.goodProbe()
        assertEquals(LegDecoderCore.PauseState.PAUSED, h.core.pauseState())
    }
}
