package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Backend-level adaptation of DESIGN-B 9.1 A, C, D, F, G, H, I, J, K on
 * [LegDecoderCore] with the scripted fake decoder and the fake clock.
 *
 * Gap ownership note: seam discontinuities (overflow/pause/mute) already get
 * their `[gap]` from the coordinator's queue drain in the foundation, so the
 * backend asserts exactly one RESET and no duplicate marker for them; the
 * backend's own `[gap]` is asserted for keep-up pauses (exactly one per
 * detection, never one per probe).
 */
class LegDecoderCoreTest {

    private val clock = FakeClock()
    private val sink = RecordingCaptionSink()
    private val decoder = FakeMoonshineDecoder(clock)
    private val chunks = ChunkBuilder()
    private var config = MoonshineConfig()
    private var core = newCore()

    private fun newCore(): LegDecoderCore =
        LegDecoderCore(PcmTapDirection.NEAR, sink, decoder, config, clock::read)

    private fun step(n: Int = 1) {
        repeat(n) { core.step() }
    }

    private fun push(n: Int, silence: Boolean = false, amplitude: Int = 10_000) {
        repeat(n) { core.pushPcm(chunks.chunk(amplitude = amplitude, silence = silence)) }
    }

    /** Steps until [predicate] holds or [max] steps ran; returns the steps used. */
    private fun stepUntil(max: Int = 500, predicate: () -> Boolean): Int {
        var used = 0
        while (used < max && !predicate()) {
            core.step()
            used++
        }
        return used
    }

    // ------------------------------------------------------------------
    // A / I: gate and basic decode
    // ------------------------------------------------------------------

    @Test
    fun silenceNeverReachesTheDecoder() {
        core.start()
        push(30, silence = true)
        step(30)
        assertEquals(0, decoder.feeds)
        assertTrue(sink.partials.isEmpty())
        assertTrue(sink.finals.isEmpty())
    }

    @Test
    fun speechFeedsTheDecoder() {
        core.start()
        push(4)
        step(4)
        assertEquals(4, decoder.feeds)
    }

    // ------------------------------------------------------------------
    // G / F: partial coalescing and finals
    // ------------------------------------------------------------------

    @Test
    fun partialsCoalesceByIntervalAndReplaceById() {
        core.start()
        var lineId = -1L
        decoder.script = { d, _ ->
            if (lineId < 0) lineId = d.emitStarted("hello")
            else d.emitChanged(lineId, "hello world")
        }
        push(1); step()
        push(1); step() // same clock instant: suppressed by the 200 ms floor
        assertEquals(1, sink.partials.size)
        clock.advance(250)
        push(1); step()
        assertEquals(2, sink.partials.size)
        assertEquals(listOf(0, 1), sink.partials.map { it.key.revision })
        assertEquals("same utterance id, replace-by-id", 1, sink.partials.map { it.key.engineUtteranceId }.distinct().size)
        assertTrue(sink.partials.all { it.key.direction == PcmTapDirection.NEAR })
    }

    @Test
    fun unchangedTextNeverRepeats() {
        core.start()
        var lineId = -1L
        decoder.script = { d, _ ->
            if (lineId < 0) lineId = d.emitStarted("same")
            else d.emitChanged(lineId, "same")
        }
        push(5)
        repeat(5) {
            step()
            clock.advance(500)
        }
        assertEquals(1, sink.partials.size)
    }

    @Test
    fun finalIsAlwaysEmittedAndTerminatesTheUtterance() {
        core.start()
        var lineId = -1L
        decoder.script = { d, _ ->
            if (lineId < 0) lineId = d.emitStarted("first")
            else d.emitCompleted(lineId, "first done")
        }
        push(1); step()
        push(1); step()
        assertEquals(1, sink.finals.size)
        assertEquals("first done", sink.finals[0].text)
        // A late partial for the closed line is still forwarded by the core;
        // the store drops it by finalised id (foundation-level test H).
    }

    // ------------------------------------------------------------------
    // C / D: seam discontinuities reset once without a duplicate gap
    // ------------------------------------------------------------------

    @Test
    fun overflowResetsOnceAndEmitsNoDuplicateGap() {
        core.start()
        step() // establishes the overflow baseline
        push(72) // 22 chunks evicted while the decoder did not run
        step()
        assertTrue("detector must react to the overflow rate", core.gapsEmitted == 1L)
        assertEquals("exactly one backend gap", 1, sink.gaps.size)
        assertEquals("keep_up", sink.gaps[0].category)
        assertEquals("initial start + one reset", 2, decoder.startCount)
        assertEquals("backlog discarded", 0, core.queueSize())
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
    }

    @Test
    fun seamTimestampJumpResetsSilently() {
        core.start()
        push(1)
        step()
        val startsBefore = decoder.startCount
        chunks.capturedAtMs += 500 // the seam skipped half a second
        push(1)
        step()
        assertEquals("decoder state reset", startsBefore + 1, decoder.startCount)
        assertTrue("the seam owns the marker, the backend must not duplicate it", sink.gaps.isEmpty())
    }

    @Test
    fun generationBoundaryFlushesFinalAndResets() {
        core.start()
        var lineId = -1L
        decoder.script = { d, _ -> if (lineId < 0) lineId = d.emitStarted("held") }
        push(1); step()
        chunks.generation = 2
        push(1); step()
        assertEquals(1, sink.finals.size)
        assertEquals("the final keeps its own generation", 1L, sink.finals[0].key.callGeneration)
        assertEquals(2, decoder.startCount)
    }

    // ------------------------------------------------------------------
    // D / K: keep-up pause, probe resume
    // ------------------------------------------------------------------

    @Test
    fun slowDecoderPausesOnceThenProbesResume() {
        decoder.costPerFeedMs = 120 // RTF 1.5: slower than real time
        core.start()
        step() // baseline
        push(60)
        stepUntil(max = 100) { core.pauseState() == LegDecoderCore.PauseState.PAUSED }
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        assertEquals("exactly one gap for the detection", 1, sink.gaps.size)
        assertEquals("backlog discarded on pause", 0, core.queueSize())
        assertEquals("the user is told once", listOf(PcmTapDirection.NEAR to true), sink.pauses)

        decoder.costPerFeedMs = 40 // RTF 0.5: the probe can now succeed
        repeat(3) {
            clock.advance(3_000)
            push(8)
            step(8)
        }
        assertEquals("three good probes", LegDecoderCore.PauseState.RESUMING, core.pauseState())
        assertEquals(3L, core.probesRun)
        assertEquals("notice goes when decoding goes on", listOf(true, false), sink.pauses.map { it.second })

        // Clear hold: keep a shallow queue so occupancy stays below 25% and
        // decode at RTF 0.5 for well over the 3 s hold.
        var guard = 0
        while (core.pauseState() == LegDecoderCore.PauseState.RESUMING && guard++ < 200) {
            push(1)
            step()
        }
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
        assertEquals("no extra gap on resume", 1, sink.gaps.size)
        assertEquals(2, sink.pauses.size)
    }

    @Test
    fun aQuickSecondPauseWaitsLongerButProbesAgain() {
        config = MoonshineConfig(
            probeIntervalMs = 100,
            probeChunks = 8,
            probeGoodStreak = 1,
        )
        core = newCore()
        decoder.costPerFeedMs = 120
        core.start()
        step()
        // First detection.
        push(60)
        stepUntil(max = 100) { core.pauseState() == LegDecoderCore.PauseState.PAUSED }
        assertEquals(1, sink.gaps.size)
        // One quick good probe resumes - but only after the 3 s overflow
        // quiet period: a fresh overflow blocks resume without resetting
        // the probe streak (DESIGN-B 6.3; matrix S09).
        decoder.costPerFeedMs = 40
        clock.advance(100)
        push(8)
        step(8)
        assertEquals(
            "good probe cannot resume while the overflow is fresher than 3 s",
            LegDecoderCore.PauseState.PAUSED,
            core.pauseState(),
        )
        clock.advance(3_000)
        push(8)
        step(8)
        assertEquals(LegDecoderCore.PauseState.RESUMING, core.pauseState())
        // Second detection right after the resume (overflow burst).
        decoder.costPerFeedMs = 120
        push(72)
        step()
        assertEquals(2, sink.gaps.size)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        assertEquals("the notice is back", listOf(true, false, true), sink.pauses.map { it.second })
        assertEquals("twice the wait", 200L, core.probeWaitMs())
        val probesBefore = core.probesRun
        clock.advance(100)
        push(8)
        step(8)
        assertEquals("not yet", probesBefore, core.probesRun)
        decoder.costPerFeedMs = 40
        clock.advance(3_000)
        push(8)
        step(8)
        assertEquals("captions come back by themselves", LegDecoderCore.PauseState.RESUMING, core.pauseState())
    }

    @Test
    fun partialsSuppressedWhilePaused() {
        config = MoonshineConfig()
        core = newCore()
        decoder.costPerFeedMs = 120
        core.start()
        step()
        push(60)
        stepUntil(max = 100) { core.pauseState() == LegDecoderCore.PauseState.PAUSED }
        val partialsAtPause = sink.partials.size
        var lineId = -1L
        decoder.script = { d, _ -> if (lineId < 0) lineId = d.emitStarted("probe text") }
        clock.advance(3_000)
        push(8)
        step(8) // probe decoded with events suppressed
        assertEquals(partialsAtPause, sink.partials.size)
        assertTrue(sink.finals.isEmpty())
    }

    // ------------------------------------------------------------------
    // Bounded tail on stop
    // ------------------------------------------------------------------

    @Test
    fun stopDrainsWithinBoundThenFinishes() {
        core.start()
        var lineId = -1L
        decoder.script = { d, _ -> if (lineId < 0) lineId = d.emitStarted("tail") }
        push(3)
        step()
        core.requestStop()
        var guard = 0
        while (core.shouldContinue() && guard++ < 100) core.step()
        assertFalse(core.shouldContinue())
        core.finishOnDecoderThread()
        assertEquals("open line flushed on stop", 1, sink.finals.size)
        assertEquals(1, decoder.freeCount)
    }

    // ------------------------------------------------------------------
    // RTF telemetry (6.2 attribution -> the report snapshot)
    // ------------------------------------------------------------------

    @Test
    fun rtfSnapshotIsNullUntilAPassRunsThenAggregates() {
        core.start()
        assertNull(core.rtfSnapshot())
        decoder.costPerFeedMs = 40 // 80 ms audio per feed at 40 ms wall -> RTF 0.5
        push(4)
        step(4)
        val snapshot = core.rtfSnapshot()!!
        assertEquals(4L, snapshot.passes)
        assertEquals(0.32, snapshot.audioSec, 1e-9)
        assertEquals(0.16, snapshot.wallSec, 1e-9)
        assertEquals(0.5, snapshot.rtf, 1e-9)
        assertEquals(0.5, snapshot.max, 1e-9)
    }
}
