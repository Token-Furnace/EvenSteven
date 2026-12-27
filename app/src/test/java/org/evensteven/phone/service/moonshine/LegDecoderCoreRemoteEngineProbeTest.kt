package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #834: an engine in another process takes audio in no time and answers later.
 * Its probes measured nothing, so a paused side stayed paused for the whole
 * call while the engine heard every word.
 */
class LegDecoderCoreRemoteEngineProbeTest {

    private class RemoteDecoder(private val answerMs: Long) : MoonshineDecoder {
        override fun setEventListener(listener: (MoonshineEvent) -> Unit) = Unit
        override fun createStream() = 1
        override fun startStream(handle: Int) = Unit
        override fun stopStream(handle: Int) = Unit
        override fun freeStream(handle: Int) = Unit
        override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) = Unit
        override fun awaitDecoded(handle: Int) = MoonshineDecoder.DecodeTime(answerMs, addedSilenceMs = 0)
    }

    private fun stateAfterProbes(answerMs: Long): LegDecoderCore.PauseState {
        val clock = FakeClock()
        val chunks = ChunkBuilder()
        val config = MoonshineConfig()
        val core = LegDecoderCore(PcmTapDirection.FAR, RecordingCaptionSink(), RemoteDecoder(answerMs), config, clock::read)
        core.start()
        core.step()
        repeat(60) { core.pushPcm(chunks.chunk(amplitude = 10_000, samples = 1280, silence = false)) }
        core.step()
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        repeat(config.probeGoodStreak) {
            clock.advance(maxOf(core.probeWaitMs(), config.overflowClearMs))
            repeat(config.probeChunks) {
                core.pushPcm(chunks.chunk(amplitude = 10_000, samples = 1280, silence = false))
                core.step()
            }
        }
        return core.pauseState()
    }

    // One probe is 8 chunks of 80 ms: 640 ms of speech.
    @Test
    fun `answers well inside real time start the captions again`() {
        assertEquals(LegDecoderCore.PauseState.RESUMING, stateAfterProbes(answerMs = 200))
    }

    @Test
    fun `answers slower than real time keep the side paused`() {
        assertEquals(LegDecoderCore.PauseState.PAUSED, stateAfterProbes(answerMs = 900))
    }

    /** The model took longer to load than the queue is long; the first step ran before the kept audio came. */
    @Test
    fun `audio kept while the model loaded is not taken for a slow phone`() {
        val chunks = ChunkBuilder()
        val sink = RecordingCaptionSink()
        val core = LegDecoderCore(PcmTapDirection.FAR, sink, RemoteDecoder(200), MoonshineConfig(), FakeClock()::read)
        core.awaitStartupAudio()
        core.start()
        core.step()
        repeat(65) { core.pushPcm(chunks.chunk(amplitude = 10_000, samples = 1280, silence = false)) }
        core.step()
        core.startupAudioDelivered()
        repeat(65) { core.step() }
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
        assertEquals(0, sink.gaps.size)
        assertEquals(0, core.queueSize())
    }
}
