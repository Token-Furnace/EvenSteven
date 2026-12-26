package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: written by Codex. */
class LegDecoderCoreStreamOwnershipTest {

    private val clock = FakeClock()
    private val sink = RecordingCaptionSink()
    private val chunks = ChunkBuilder()

    private fun newCore(
        config: MoonshineConfig = MoonshineConfig(),
        decoder: MoonshineDecoder = FakeMoonshineDecoder(clock),
    ): LegDecoderCore =
        LegDecoderCore(PcmTapDirection.NEAR, sink, decoder, config, clock::read)

    // ------------------------------------------------------------------
    // Continuity across audio formats
    // ------------------------------------------------------------------

    /**
     * PcmChunk.startSeq counts at the ring's NATIVE rate while samples are
     * 16 kHz (PcmDelivery.kt: "startSeq ... native-rate sample counting as
     * produced by the ring"). Assembly must therefore never compare a
     * startSeq delta with a 16 kHz sample count: with 3x native rate and
     * sub-block chunks, a faulty comparison flushes a block on every push.
     *
     */
    @Test
    fun subChunksAssembleAcrossANativeRateSequence() {
        val core = newCore()
        core.start()
        repeat(3) { i ->
            // 320 delivered 16 kHz samples = 960 native-rate sequence steps.
            chunks.startSeq = i * 960L
            core.pushPcm(chunks.chunk(samples = 320))
        }
        assertEquals(
            "960 samples must still be one partial assembly block, not three queue entries",
            0,
            core.queueSize(),
        )
    }

    // ----------------------------------------------------------------------
    // Recovery: audio booked for the old stream must not price the new one
    // ----------------------------------------------------------------------

    /**
     * pendingAudioSec holds audio fed to the stream that is about to be
     * discarded. If a seam discontinuity resets the stream without zeroing it,
     * the next analysis pass is charged for audio the fresh stream never saw,
     * inflating audioSec and making RTF look better than it is.
     *
     */
    @Test
    fun streamResetDoesNotChargeOldAudioToTheNextPass() {
        val decoder = FakeMoonshineDecoder(clock)
        val core = newCore(decoder = decoder)
        core.start()

        core.pushPcm(chunks.chunk())
        core.step() // cost 0 ms: no analysis pass, 80 ms stays pending

        chunks.capturedAtMs += 500 // the seam skipped half a second
        core.pushPcm(chunks.chunk())
        decoder.costPerFeedMs = 10 // now the pass is measurable
        core.step()

        val snapshot = core.rtfSnapshot()
            ?: throw AssertionError("the measured pass must be reported")
        assertEquals(
            "the pass must account 80 ms of fresh audio, not 160 ms from two streams",
            0.08,
            snapshot.audioSec,
            1e-9,
        )
    }

    // ------------------------------------------------------------------
    // Resource ownership when opening a stream fails
    // ------------------------------------------------------------------

    /** Decoder whose stream handle is created but whose start always fails. */
    private class FailingStartDecoder : MoonshineDecoder {
        var created = 0
        var freed = 0
        var starts = 0

        override fun setEventListener(listener: (MoonshineEvent) -> Unit) {}
        override fun createStream(): Int = ++created
        override fun startStream(handle: Int) {
            starts++
            throw IllegalStateException("start failed")
        }
        override fun stopStream(handle: Int) {}
        override fun freeStream(handle: Int) {
            freed++
        }
        override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {}
        override fun isReady(): Boolean = true
    }

    /**
     * Codex's core opened a new stream for every chunk. Ours starts the same
     * stream again, and after a few failures it frees it, pauses and tries a new
     * one only at the next probe. No handle may leak and no idle step may try.
     */
    @Test
    fun failedStartsReleaseAllHandlesAndDoNotSpinOnAnEmptyQueue() {
        val decoder = FailingStartDecoder()
        val core = newCore(decoder = decoder)
        core.start()
        repeat(5) {
            core.pushPcm(chunks.chunk())
            core.step()
        }
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        assertEquals(1, decoder.created)
        assertEquals(decoder.created, decoder.freed)
        val starts = decoder.starts
        repeat(5) { core.step() }
        assertEquals(1, decoder.created)
        assertEquals(starts, decoder.starts)

        clock.advance(core.probeWaitMs())
        repeat(MoonshineConfig().probeChunks) {
            core.pushPcm(chunks.chunk())
            core.step()
        }
        assertEquals("the probe tries a new stream", 2, decoder.created)
        assertEquals(decoder.created, decoder.freed)
    }

    @Test
    fun aStreamThatFailedToStartOnceIsFreedAtTheEndAndNotRetriedWhileIdle() {
        val decoder = FailingStartDecoder()
        val core = newCore(decoder = decoder)
        core.start()
        core.pushPcm(chunks.chunk())
        core.step()
        val starts = decoder.starts
        repeat(5) { core.step() }
        assertEquals(1, decoder.created)
        assertEquals(starts, decoder.starts)
        core.finishOnDecoderThread()
        assertEquals(decoder.created, decoder.freed)
    }
}
