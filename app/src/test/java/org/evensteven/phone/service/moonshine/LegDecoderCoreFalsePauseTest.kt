package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "This phone can't keep up" must mean exactly that (#834). These tests keep
 * live audio arriving every 80 ms of fake time while the decoder works, as in
 * a real call; the older slow-load tests push nothing during the drain.
 */
class LegDecoderCoreFalsePauseTest {

    private val clock = FakeClock()
    private val decoder = FakeMoonshineDecoder(clock).apply { ready = false }
    private val sink = RecordingCaptionSink()
    private val chunks = ChunkBuilder()
    private val config = MoonshineConfig()
    private val core = LegDecoderCore(PcmTapDirection.NEAR, sink, decoder, config, clock::read)
    private var nextPushMs = 0L

    /** Runs [durationMs] of call time: one chunk per 80 ms, decoder as fast as its cost allows. */
    private fun run(durationMs: Long, silence: (Long) -> Boolean = { false }) {
        val end = clock.read() + durationMs
        while (clock.read() < end) {
            while (nextPushMs <= clock.read()) {
                core.pushPcm(chunks.chunk(amplitude = 10_000, silence = silence(nextPushMs)))
                nextPushMs += config.chunkMs
            }
            val before = clock.read()
            core.step()
            if (clock.read() == before) clock.advance(config.pollMs)
        }
    }

    private fun keepUpGaps() = sink.gaps.count { it.category == "keep_up" }

    private fun begin() {
        core.start()
        nextPushMs = clock.read()
    }

    @Test
    fun fastPhoneIsNotPausedAfterASlowModelLoad() {
        for (loadMs in listOf(3_000L, 5_000L, 10_000L)) {
            val fresh = LegDecoderCoreFalsePauseTest()
            fresh.begin()
            fresh.run(loadMs)
            fresh.decoder.costPerFeedMs = 40 // RTF 0.5: twice as fast as needed
            fresh.decoder.ready = true
            fresh.run(30_000)
            assertEquals("no pause at RTF 0.5 after a $loadMs ms load", 0, fresh.keepUpGaps())
            assertEquals("no audio lost after a $loadMs ms load", 0L, fresh.core.droppedSampleCount())
        }
    }

    @Test
    fun audioLostDuringALongLoadIsNotCountedAsOverload() {
        begin()
        run(30_000) // longer than the retained pre-roll
        decoder.costPerFeedMs = 5
        decoder.ready = true
        run(30_000)
        assertEquals(1, sink.gaps.count { it.category == "startup_overflow" })
        assertEquals(0, keepUpGaps())
    }

    @Test
    fun slowPhoneIsStillPausedAfterASlowModelLoad() {
        begin()
        run(5_000)
        decoder.costPerFeedMs = 120 // RTF 1.5: really too slow
        decoder.ready = true
        run(30_000)
        assertTrue("a real overload must still pause", keepUpGaps() >= 1)
    }

    @Test
    fun silentProbesDoNotKeepAPausedLegPaused() {
        decoder.ready = true
        begin()
        decoder.costPerFeedMs = 160
        run(12_000)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        decoder.costPerFeedMs = 20
        // Normal turn-taking: 4 s speech, 4 s listening.
        run(60_000) { t -> (t / 4_000) % 2 == 1L }
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
    }

    /** S20, both sides speaking: one 2.1 s pass while the leg keeps up on average (#834). */
    @Test
    fun oneLongPassDoesNotPauseALegThatKeepsUpOnAverage() {
        decoder.ready = true
        begin()
        decoder.script = { d, _ -> clock.advance(if (d.feeds == 20) 2_100 else 20) }
        run(20_000)
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
        assertEquals(0, keepUpGaps())
        assertEquals("nothing was dropped", 0L, core.droppedSampleCount())
    }

    /** The first pass on a fresh stream is slow; it must not undo a good resume (#834). */
    @Test
    fun slowFirstPassAfterResumeDoesNotPauseAgain() {
        pauseByOverload()
        var firstPass = true
        decoder.script = { _, _ ->
            val resumed = core.pauseState() == LegDecoderCore.PauseState.RESUMING
            clock.advance(if (resumed && firstPass) 2_100 else 20)
            if (resumed) firstPass = false
        }
        run(40_000)
        assertEquals("the leg resumed", false, firstPass)
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
        assertEquals("paused once, then back for good", listOf(true, false), sink.pauses.map { it.second })
        assertEquals(1, keepUpGaps())
    }

    /** A phone that stays too slow is paused again, and shown captions that stop get a gap. */
    @Test
    fun resumeStillFailsWhenThePhoneStaysTooSlow() {
        pauseByOverload()
        decoder.script = { d, _ ->
            val resumed = core.pauseState() == LegDecoderCore.PauseState.RESUMING
            clock.advance(if (resumed) 75 else 20) // RTF 0.94: too slow to clear, no overflow
            if (resumed) d.emitChanged(1L, "word ${d.feeds}")
        }
        run(25_000)
        assertEquals(listOf(true, false, true), sink.pauses.map { it.second }.take(3))
        assertTrue("captions were shown, so their end is marked", keepUpGaps() >= 2)
    }

    /** A pause in speech or a hold ends the violation; the next slow pass starts a new one. */
    @Test
    fun silenceOrHoldWhileResumingRestartsTheViolationTimer() {
        for (hold in listOf(false, true)) {
            val t = LegDecoderCoreFalsePauseTest()
            t.resumeAfterOverload()
            t.decoder.script = { _, _ -> t.clock.advance(840) }
            t.run(900) // one slow pass: the violation starts
            // Decode what is still queued, so that nothing old follows the hold.
            t.decoder.script = { _, _ -> }
            while (t.core.step()) Unit
            t.nextPushMs = t.clock.read()
            if (hold) {
                t.clock.advance(5_000)
                t.nextPushMs = t.clock.read()
                t.chunks.generation++
            } else {
                t.run(5_000) { true }
            }
            t.decoder.script = { _, _ -> t.clock.advance(840) }
            t.run(900)
            assertEquals("hold=$hold", LegDecoderCore.PauseState.RESUMING, t.core.pauseState())
        }
    }

    /** Partials can be held back during a resume; the flushed text still needs its gap. */
    @Test
    fun failedResumeThatOnlyFlushedTextIsMarked() {
        resumeAfterOverload()
        decoder.costPerFeedMs = 0
        val gapsBefore = keepUpGaps()
        val partialsBefore = core.partialsEmitted
        var pass = 0
        decoder.script = { d, _ ->
            pass++
            // One long pass fills the queue above the level where partials are held back.
            clock.advance(if (pass == 1) 3_300 else 60)
            if (pass == 2) d.emitStarted("words")
        }
        run(7_000)
        assertEquals("the text was never shown", partialsBefore, core.partialsEmitted)
        assertEquals("words", sink.finals.last().text)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        assertEquals(gapsBefore + 1, keepUpGaps())
    }

    @Test
    fun hangUpDecodesTheWholeQueueWhenTheLegKeepsUp() {
        decoder.ready = true
        begin()
        decoder.costPerFeedMs = 60
        core.step()
        repeat(config.queueCapacityChunks) { core.pushPcm(chunks.chunk()) }
        stopAndFinish()
        assertEquals("every queued chunk", config.queueCapacityChunks, decoder.feeds)
        assertEquals(0, sink.gaps.size)
    }

    @Test
    fun hangUpDuringALongPassMarksTheSpeechItLoses() {
        decoder.ready = true
        begin()
        core.step()
        repeat(config.queueCapacityChunks) { core.pushPcm(chunks.chunk()) }
        decoder.script = { d, _ ->
            d.emitStarted("last words")
            clock.advance(config.stopDrainBoundMs + 1)
        }
        stopAndFinish()
        assertEquals(1, decoder.feeds)
        assertEquals(1, sink.finals.size)
        assertEquals(listOf("stop_truncated"), sink.gaps.map { it.category })
    }

    @Test
    fun hangUpWithOnlySilenceLeftIsNoLoss() {
        decoder.ready = true
        begin()
        core.step()
        core.pushPcm(chunks.chunk(silence = true))
        core.requestStop()
        clock.advance(config.stopDrainBoundMs + 1)
        core.finishOnDecoderThread()
        assertEquals(0, sink.gaps.size)
    }

    @Test
    fun hangUpWhileResumingDecodesTheTail() {
        resumeAfterOverload()
        while (core.step()) Unit
        assertEquals(LegDecoderCore.PauseState.RESUMING, core.pauseState())
        val before = decoder.feeds
        repeat(10) { core.pushPcm(chunks.chunk()) }
        stopAndFinish()
        assertEquals(10, decoder.feeds - before)
    }

    /** The backend gives up on a stuck decoder thread: its open text is saved, then the gap. */
    @Test
    fun abandonedLegSavesItsOpenText() {
        decoder.ready = true
        begin()
        decoder.script = { d, _ -> d.emitStarted("last words") }
        core.pushPcm(chunks.chunk())
        core.step()
        core.markAbandoned()
        assertEquals(listOf("last words"), sink.finals.map { it.text })
        assertEquals(listOf("stop_truncated"), sink.gaps.map { it.category })
    }

    @Test
    fun abandonedPausedLegGetsNoSecondGap() {
        pauseByOverload()
        val before = sink.gaps.size
        core.markAbandoned()
        assertEquals(before, sink.gaps.size)
    }

    @Test
    fun hangUpWhileTheModelLoadsDoesNotWaitAndMarksTheSpeech() {
        begin()
        run(1_000)
        core.requestStop()
        assertEquals(false, core.shouldContinue())
        core.finishOnDecoderThread()
        assertEquals(listOf("stop_truncated"), sink.gaps.map { it.category })
    }

    /** A partial block cannot be stepped, so it must not hold the hang-up open. */
    @Test
    fun hangUpDoesNotWaitForAPartialBlock() {
        decoder.ready = true
        begin()
        core.step()
        core.pushPcm(chunks.chunk(samples = 640))
        core.requestStop()
        assertEquals(false, core.shouldContinue())
        core.finishOnDecoderThread()
        assertEquals("the block is still decoded", 640L, decoder.fedSamples)
    }

    private fun stopAndFinish() {
        core.requestStop()
        while (core.shouldContinue()) core.step()
        core.finishOnDecoderThread()
    }

    private fun resumeAfterOverload() {
        pauseByOverload()
        decoder.costPerFeedMs = 20 // a probe that costs nothing measures nothing
        var guard = 0
        while (core.pauseState() != LegDecoderCore.PauseState.RESUMING && guard++ < 2_000) run(80)
        assertEquals(LegDecoderCore.PauseState.RESUMING, core.pauseState())
    }

    private fun pauseByOverload() {
        decoder.ready = true
        begin()
        decoder.costPerFeedMs = 160
        run(12_000)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        decoder.costPerFeedMs = 0
    }
}
