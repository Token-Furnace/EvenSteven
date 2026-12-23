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
            clock.advance(if (resumed && firstPass) 840 else 20)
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

    private fun pauseByOverload() {
        decoder.ready = true
        begin()
        decoder.costPerFeedMs = 160
        run(12_000)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        decoder.costPerFeedMs = 0
    }
}
