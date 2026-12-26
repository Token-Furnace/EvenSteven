package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: audio from before a hold is never fed to the same stream as audio from after it. */
class LegDecoderCoreHoldSpliceTest {

    private val clock = FakeClock()
    private val sink = RecordingCaptionSink()
    private val decoder = FakeMoonshineDecoder(clock)
    private val chunks = ChunkBuilder()
    private val core = LegDecoderCore(PcmTapDirection.NEAR, sink, decoder, MoonshineConfig(), clock::read)

    /** Per feed: the stream it went to (start count) and the values of its samples. */
    private val feeds = mutableListOf<Pair<Int, Set<Int>>>()

    private fun record() {
        decoder.script = { d, pcm -> feeds += d.startCount to pcm.map { it.toInt() }.toSet() }
    }

    private fun push(amplitude: Int, samples: Int = 1280) =
        core.pushPcm(chunks.chunk(amplitude = amplitude, samples = samples))

    private fun assertNoStreamHeardBoth() {
        for ((stream, heard) in feeds.groupBy({ it.first }, { it.second })) {
            val values = heard.flatten().toSet()
            assertTrue("stream $stream heard both sides of the hold: $values", values.size == 1)
        }
    }

    @Test
    fun aPartialBlockFromBeforeAHoldStaysOnItsOwnStream() {
        record()
        core.start()
        push(BEFORE); push(BEFORE, samples = 640)
        chunks.generation = 2L
        push(AFTER)
        while (core.step()) Unit
        assertEquals(listOf(1, 1, 2), feeds.map { it.first })
        assertNoStreamHeardBoth()
    }

    @Test
    fun aHalfFilledProbeFromBeforeAHoldIsNotFedAfterIt() {
        core.start()
        core.step()
        repeat(72) { push(BEFORE) }
        core.step()
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        record()
        clock.advance(3_000)
        repeat(4) { push(BEFORE) } // half a probe
        while (core.step()) Unit
        chunks.generation = 2L
        repeat(8) { push(AFTER) }
        while (core.step()) Unit
        assertEquals("the probe ran after the hold", 1L, core.probesRun)
        assertNoStreamHeardBoth()
    }

    @Test
    fun aPartialBlockAtHangUpStaysOnItsOwnStream() {
        record()
        core.start()
        push(BEFORE)
        core.step()
        chunks.generation = 2L
        push(AFTER, samples = 640) // too short for a whole block, then hang up
        core.requestStop()
        core.finishOnDecoderThread()
        assertEquals(2, feeds.size)
        assertNoStreamHeardBoth()
    }

    /** The same call generation, but the seam skipped audio in the middle of a block. */
    @Test
    fun aBlockIsNeverSplicedAcrossSkippedAudio() {
        record()
        core.start()
        push(BEFORE, samples = 640)
        chunks.capturedAtMs += 5_000
        push(AFTER)
        push(AFTER)
        while (core.step()) Unit
        assertNoStreamHeardBoth()
    }

    private companion object {
        const val BEFORE = 10_000
        const val AFTER = 12_000
    }
}
