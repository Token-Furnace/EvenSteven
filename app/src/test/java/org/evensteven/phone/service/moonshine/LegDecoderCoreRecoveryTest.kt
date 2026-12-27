package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: engine failures, automatic restarts and switching one side off in a call. */
class LegDecoderCoreRecoveryTest {

    private val clock = FakeClock()
    private val sink = RecordingCaptionSink()
    private val decoder = FakeMoonshineDecoder(clock)
    private val chunks = ChunkBuilder()
    private val config = MoonshineConfig()
    private var fallingBehind = 0
    private val core =
        LegDecoderCore(PcmTapDirection.NEAR, sink, decoder, config, clock::read) { fallingBehind++ }
    private var nextPushMs = 0L
    private var silent = false

    /** A call in real time: one chunk per 80 ms, the decoder as fast as its cost allows. */
    private fun run(durationMs: Long) {
        val end = clock.read() + durationMs
        while (clock.read() < end) {
            while (nextPushMs <= clock.read()) {
                core.pushPcm(chunks.chunk(silence = silent))
                nextPushMs += config.chunkMs
            }
            val before = clock.read()
            core.step()
            if (clock.read() == before) clock.advance(config.pollMs)
        }
    }

    private fun gaps() = sink.gaps.map { it.category }

    private fun runUntil(state: LegDecoderCore.PauseState, maxMs: Long = 120_000) {
        val end = clock.read() + maxMs
        while (core.pauseState() != state && clock.read() < end) run(80)
        assertEquals(state, core.pauseState())
    }

    /** Bounded, so that a regression fails here instead of hanging the build. */
    private fun runWhile(message: String, maxMs: Long = 300_000, condition: () -> Boolean) {
        val end = clock.read() + maxMs
        while (condition()) {
            assertTrue(message, clock.read() < end)
            run(80)
        }
    }

    private fun failing(costMs: Long = 0L): (FakeMoonshineDecoder, ShortArray) -> Unit = { _, _ ->
        clock.advance(costMs)
        throw IllegalStateException("engine")
    }

    // ---- engine failures ----

    @Test
    fun aFailedCallIsNoPassAndKeepsTheWordsBeforeItsGap() {
        core.start()
        decoder.script = { d, _ -> clock.advance(20); d.emitStarted("words") }
        run(80)
        val passes = core.rtfSnapshot()!!.passes
        decoder.script = failing(costMs = 10)
        core.pushPcm(chunks.chunk())
        val starts = decoder.startCount
        core.step()
        assertEquals("a failed call measured nothing", passes, core.rtfSnapshot()!!.passes)
        assertEquals(listOf("words"), sink.finals.map { it.text })
        assertEquals(listOf("engine_error"), gaps())
        assertEquals("fresh stream", starts + 1, decoder.startCount)
        assertEquals("one failure does not pause", LegDecoderCore.PauseState.RUNNING, core.pauseState())
    }

    @Test
    fun anErrorEventIsAFailureToo() {
        core.start()
        decoder.script = { d, _ -> clock.advance(20); d.listener?.invoke(MoonshineEvent.Error("x")) }
        run(80)
        assertNull(core.rtfSnapshot())
        assertEquals(listOf("engine_error"), gaps())
    }

    @Test
    fun aBrokenEnginePausesWithOneGapAndNeverResumesOnFailedProbes() {
        core.start()
        decoder.script = failing(costMs = 10) // fails fast: looked like a very fast phone
        run(60_000)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        assertEquals(listOf(true), sink.pauses.map { it.second })
        assertEquals(listOf("engine_error"), gaps())
        assertTrue("it keeps trying", core.probesRun >= 3)
        assertEquals("the speed is not the reason", 0, fallingBehind)
        decoder.script = { _, _ -> clock.advance(20) }
        run(60_000)
        assertEquals("and comes back", LegDecoderCore.PauseState.RUNNING, core.pauseState())
        assertEquals(1, sink.gaps.size)
    }

    /** Between two passes the library only buffers, and that works on a broken engine too. */
    @Test
    fun bufferingCallsBetweenFailedPassesDoNotHideABrokenEngine() {
        core.start()
        decoder.script = { d, _ -> if (d.feeds % 3 == 0) failing(20)(d, ShortArray(0)) }
        run(3_000)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        assertEquals(listOf("engine_error"), gaps())
    }

    @Test
    fun aStreamThatCannotBeOpenedIsMarkedAndTriedAgain() {
        core.start()
        decoder.failCreate = true
        run(10_000)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        assertEquals(listOf("engine_error"), gaps())
        assertEquals(0, decoder.feeds)
        decoder.failCreate = false
        decoder.costPerFeedMs = 20
        runUntil(LegDecoderCore.PauseState.RUNNING)
    }

    @Test
    fun aStreamThatDoesNotRestartGetsNoAudio() {
        core.start()
        core.step()
        decoder.script = failing()
        decoder.failStart = true
        run(400)
        assertEquals("only the call that failed", 1, decoder.feeds)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
    }

    @Test
    fun aFailureInTheLastBlockIsMarked() {
        core.start()
        core.step()
        core.pushPcm(chunks.chunk(samples = 640))
        decoder.script = failing()
        core.requestStop()
        core.finishOnDecoderThread()
        assertEquals(listOf("engine_error"), gaps())
    }

    @Test
    fun aDeadStreamIsReplacedByANewOne() {
        core.start()
        decoder.firstStreamDead = true // restarting it "works", audio never does
        decoder.costPerFeedMs = 20
        runUntil(LegDecoderCore.PauseState.PAUSED)
        runUntil(LegDecoderCore.PauseState.RUNNING, maxMs = 30_000)
        assertEquals(2, decoder.createCount)
        assertEquals("the dead one is released", 1, decoder.freeCount)
        assertEquals(1, sink.gaps.size)
    }

    // ---- automatic restart ----

    /** The long waits are for a phone that is too slow, not for a pause in the talk. */
    @Test
    fun aProbeThatMeetsSilenceDoesNotUseUpALongWait() {
        core.start()
        decoder.costPerFeedMs = 160
        runUntil(LegDecoderCore.PauseState.PAUSED)
        runWhile("the wait never reached its limit") { core.probeWaitMs() < config.probeIntervalMaxMs }
        decoder.costPerFeedMs = 20
        val probes = core.probesRun
        silent = true
        runWhile("no probe ran") { core.probesRun == probes }
        silent = false
        assertEquals(config.probeIntervalMs, core.probeWaitMs())
        runUntil(LegDecoderCore.PauseState.RESUMING, maxMs = 12_000) // three short waits
    }

    @Test
    fun aFailedProbeIsNotAGoodOne() {
        core.start()
        decoder.costPerFeedMs = 160
        runUntil(LegDecoderCore.PauseState.PAUSED)
        decoder.costPerFeedMs = 0
        // Real, fast passes first, then a failure in the same probe.
        var calls = 0
        decoder.script = { _, _ -> clock.advance(20); if (++calls % 8 == 0) throw IllegalStateException("engine") }
        run(60_000)
        assertTrue(core.probesRun >= 3)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        assertTrue(core.probeWaitMs() > config.probeIntervalMs)
    }

    @Test
    fun theWaitBetweenProbesGrowsToItsLimitAndCaptionsStillComeBack() {
        core.start()
        decoder.costPerFeedMs = 160
        runUntil(LegDecoderCore.PauseState.PAUSED)
        val waits = LinkedHashSet<Long>()
        repeat(1_500) { waits += core.probeWaitMs(); run(80) }
        assertEquals(listOf(3_000L, 6_000L, 12_000L, 24_000L, 30_000L), waits.toList())
        assertEquals(1, fallingBehind)
        decoder.costPerFeedMs = 20
        runUntil(LegDecoderCore.PauseState.RUNNING, maxMs = 45_000)
        assertEquals("one lost stretch, one gap", 1, sink.gaps.size)
    }

    @Test
    fun aStableStretchMakesTheNextWaitShortAgain() {
        core.start()
        decoder.costPerFeedMs = 160
        run(30_000)
        assertTrue(core.probeWaitMs() > config.probeIntervalMs)
        decoder.costPerFeedMs = 20
        runUntil(LegDecoderCore.PauseState.RUNNING)
        run(config.stableRunMs)
        decoder.costPerFeedMs = 160
        runUntil(LegDecoderCore.PauseState.PAUSED)
        assertEquals(config.probeIntervalMs, core.probeWaitMs())
    }

    // ---- one side off ----

    @Test
    fun aSideThatIsOffCostsNothingAndLeavesNoTrace() {
        core.start()
        core.setDecoding(false)
        run(10_000)
        assertEquals(0, decoder.createCount)
        assertEquals(0, decoder.feeds)
        core.requestStop()
        core.finishOnDecoderThread()
        assertTrue(sink.partials.isEmpty() && sink.finals.isEmpty() && sink.gaps.isEmpty())
    }

    @Test
    fun switchingOffKeepsTheWordsSoFarMarksTheQueuedOnesAndSwitchingOnStartsFresh() {
        core.start()
        decoder.script = { d, _ -> clock.advance(20); if (d.feeds == 1) d.emitStarted("before") }
        run(800)
        val lostFromMs = chunks.capturedAtMs
        repeat(20) { core.pushPcm(chunks.chunk()) } // still queued when it goes off
        val switchMs = chunks.capturedAtMs
        core.setDecoding(false)
        val feeds = decoder.feeds
        val starts = decoder.startCount
        run(5_000)
        assertEquals(feeds, decoder.feeds)
        assertEquals(listOf("before"), sink.finals.map { it.text })
        core.setDecoding(true)
        run(800)
        assertTrue(decoder.feeds > feeds)
        assertTrue("not the old stream", decoder.startCount > starts)
        val gap = sink.gaps.single()
        assertEquals(lostFromMs, gap.key.capturedAtMs)
        assertEquals("up to the switch", switchMs, gap.key.capturedAtMs + gap.spanMs)
    }

    /** A phone that cools down switches the other side on again (CPU route heat pause). */
    @Test
    fun theOtherSideDecodesAgainOnAFreshStreamAfterBeingOff() {
        val far = LegDecoderCore(PcmTapDirection.FAR, sink, decoder, config, clock::read)
        val builder = ChunkBuilder(PcmTapDirection.FAR)
        fun talk(count: Int) = repeat(count) {
            far.pushPcm(builder.chunk())
            far.step()
            clock.advance(config.chunkMs.toLong())
        }
        far.start()
        talk(10)
        far.setDecoding(false)
        talk(10)
        val feeds = decoder.feeds
        val starts = decoder.startCount
        far.setDecoding(true)
        talk(10)
        assertTrue(decoder.feeds > feeds)
        assertTrue("not the old stream", decoder.startCount > starts)
    }

    @Test
    fun queuedSilenceIsNoLoss() {
        core.start()
        decoder.costPerFeedMs = 20
        run(800)
        repeat(20) { core.pushPcm(chunks.chunk(silence = true)) } // the gate is still open for the first ones
        core.setDecoding(false)
        run(800)
        assertEquals(emptyList<String>(), gaps())
    }

    @Test
    fun speechTheEngineOnlyBufferedIsLostToo() {
        core.start()
        repeat(3) { core.pushPcm(chunks.chunk()) }
        repeat(3) { core.step() } // too fast for an analysis pass
        core.setDecoding(false)
        core.step()
        assertEquals(listOf(0L to 240L), sink.gaps.map { it.key.capturedAtMs to it.spanMs })
    }

    @Test
    fun speechEvictedBeforeTheSwitchIsUnderTheSameGap() {
        core.start()
        core.step()
        repeat(config.queueCapacityChunks + 100) { core.pushPcm(chunks.chunk()) }
        core.setDecoding(false)
        core.step()
        assertEquals(1, sink.gaps.size)
    }

    @Test
    fun speechWaitingForTheModelIsMarkedToo() {
        decoder.ready = false
        core.start()
        repeat(20) { core.pushPcm(chunks.chunk()) }
        core.step()
        core.setDecoding(false)
        core.step()
        assertEquals(1L, sink.gaps.single().key.callGeneration)
        assertEquals(0L to 1600L, sink.gaps.single().let { it.key.capturedAtMs to it.spanMs })
    }

    /** It goes off only when the user wants no captions at all. */
    @Test
    fun switchingTheOtherSideOffIsNoLoss() {
        val far = LegDecoderCore(PcmTapDirection.FAR, sink, decoder, config, clock::read)
        val builder = ChunkBuilder(PcmTapDirection.FAR)
        far.start()
        repeat(20) { far.pushPcm(builder.chunk()) }
        far.step()
        far.setDecoding(false)
        far.step()
        assertEquals(emptyList<String>(), gaps())
    }

    @Test
    fun hangingUpWhileThePassOfTheSwitchIsStuckStillMarksTheLoss() {
        core.start()
        var marked = emptyList<String>()
        decoder.script = { _, _ ->
            core.setDecoding(false)
            core.markAbandoned()
            marked = gaps()
        }
        run(80)
        assertEquals(listOf("stop_truncated"), marked)
    }

    @Test
    fun switchingOffDuringAPassDropsItsTextAndMarksItAsOneGap() {
        core.start()
        decoder.script = { d, _ ->
            core.setDecoding(false) // from the UI thread, while the pass runs
            d.emitStarted("too late")
            throw IllegalStateException("engine")
        }
        run(800)
        assertTrue(sink.partials.isEmpty() && sink.finals.isEmpty())
        assertEquals(listOf(0L to 80L), sink.gaps.map { it.key.capturedAtMs to it.spanMs })
    }

    @Test
    fun switchingOffEndsAPause() {
        core.start()
        decoder.costPerFeedMs = 160
        runUntil(LegDecoderCore.PauseState.PAUSED)
        core.setDecoding(false)
        run(5_000)
        assertEquals(listOf(true, false), sink.pauses.map { it.second })
        assertEquals("only the gap of the pause", 1, sink.gaps.size)
    }

    @Test
    fun loadFromBeforeTheSwitchDoesNotPauseTheFreshSide() {
        core.start()
        core.step()
        repeat(56) { core.pushPcm(chunks.chunk()) } // evicts more than the trigger allows
        core.setDecoding(false)
        core.step()
        core.setDecoding(true)
        core.pushPcm(chunks.chunk())
        core.step()
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
        assertEquals("only the words lost by the switch", 1, sink.gaps.size)
    }

    /** Three lost chunks on each side of the switch: only together would they pause the leg. */
    @Test
    fun lossCountedBeforeTheSwitchIsNotAddedToTheFreshSide() {
        core.start()
        core.step()
        repeat(config.queueCapacityChunks + 3) { core.pushPcm(chunks.chunk()) }
        core.step()
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
        core.setDecoding(false)
        core.step()
        core.setDecoding(true)
        repeat(config.queueCapacityChunks + 3) { core.pushPcm(chunks.chunk()) }
        core.step()
        assertEquals(6L, core.overflowEventCount())
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
    }

    @Test
    fun switchingFromAnotherThreadMakesNoEngineCallThere() {
        core.start()
        run(800)
        for (on in listOf(false, true)) {
            Thread { core.setDecoding(on) }.apply { start(); join() }
            run(800)
        }
        assertEquals(setOf(Thread.currentThread()), decoder.callers.toSet())
    }

    // ---- falling behind ----

    @Test
    fun fallingBehindIsToldOnceAndOnlyWhileBothSidesAreDecoded() {
        for (nearOn in listOf(true, false)) {
            val sink = RecordingCaptionSink()
            val core = MoonshineBackendCore(sink, { FakeMoonshineDecoder(clock, it) }, nowMs = clock::read)
            core.setDecoding(PcmTapDirection.NEAR, nearOn)
            core.start()
            for (direction in PcmTapDirection.entries) {
                core.step(direction)
                val builder = ChunkBuilder(direction)
                repeat(72) { core.pushPcm(builder.chunk()) }
                core.step(direction)
            }
            assertEquals("near on: $nearOn", if (nearOn) 2 else 1, sink.pauses.count { it.second })
            assertEquals("near on: $nearOn", if (nearOn) 1 else 0, sink.fallingBehind)
        }
    }
}
