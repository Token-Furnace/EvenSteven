package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: broken engines, holds and lost chunks around a probe. Written by Codex, adapted to the growing waits. */
class LegDecoderCorePausedLossTest {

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

    private fun pause() {
        decoder.costPerFeedMs = 120
        core.start()
        step()
        push(60)
        step(60)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        decoder.costPerFeedMs = 40
    }

    private fun probe() {
        clock.advance(core.probeWaitMs())
        push(8)
        step(8)
    }

    @Test
    fun brokenFeedsCannotRecover() {
        pause()
        decoder.script = { _, _ -> error("decoder offline") }
        repeat(3) { probe() }
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        decoder.script = { _, _ -> }
        repeat(3) { probe() }
        assertEquals(LegDecoderCore.PauseState.RESUMING, core.pauseState())
    }

    @Test
    fun failedProbeRestartsEvidence() {
        pause()
        repeat(2) { probe() }
        var count = 0
        decoder.script = { _, _ -> if (++count == 3) error("one bad feed") }
        probe()
        repeat(2) { probe() }
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        probe()
        assertEquals(LegDecoderCore.PauseState.RESUMING, core.pauseState())
    }

    @Test
    fun oldAudioDoesNotCrossHold() {
        pause()
        clock.advance(3000)
        decoder.fedFirstValues.clear()
        push(4, amplitude = 12345)
        step(4)
        chunks.generation++
        push(8)
        step(8)
        assertFalse(decoder.fedFirstValues.contains(12345))
        assertTrue(decoder.fedFirstValues.isNotEmpty())
    }

    @Test
    fun freshOverflowWhilePausedBlocksRecovery() {
        config = MoonshineConfig(probeGoodStreak = 1)
        core = newCore()
        pause()
        clock.advance(4000)
        push(config.queueCapacityChunks + 8)
        step(8)
        assertTrue(core.probesRun > 0)
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
    }

    @Test
    fun continuousNative48kAudioResampledTo16k() {
        core.start()
        step()
        repeat(20) {
            core.pushPcm(chunks.chunk(samples = 320))
            chunks.startSeq += 640 // 960 samples per 20 ms native at 48 kHz
            step()
        }
        assertEquals(6400L, decoder.fedSamples)
    }

    @Test
    fun droppedAudioIsNotKeptInSideMap() {
        core.start()
        step()
        repeat(2000) {
            chunks.capturedAtMs += 250
            push(1)
        }
        val retained = core.javaClass.declaredFields.sumOf { f ->
            f.isAccessible = true
            (f.get(core) as? Map<*,*>)?.keys?.count { it is ShortArray } ?: 0
        }
        assertTrue("retained PCM keys: $retained, queue: ${core.queueSize()}", retained <= core.queueSize())
    }

    @Test
    fun oneEvictionInsideAProbeDiscardsThePrefix() {
        pause()
        clock.advance(4000)
        decoder.fedFirstValues.clear()
        push(4, amplitude = 12345)
        step(4)
        val before = core.overflowEventCount()
        push(config.queueCapacityChunks + 1)
        step(8)
        assertEquals(1L, core.overflowEventCount() - before)
        assertEquals("fresh audio still probed", 8, decoder.fedFirstValues.size)
        assertFalse("old prefix spliced after a dropped chunk", decoder.fedFirstValues.contains(12345))
    }
}
