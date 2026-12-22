package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmChunkSink
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * #834 foundation: end-to-end in-memory proof of the per-call captions
 * pipeline - real PcmTapQueue + real resampler + real CaptionStore, with a
 * scripted fake backend instead of a real ASR engine.
 *
 * What is proven here: drain delivery, 16 kHz conversion, leg separation,
 * generation/stale handling, the NEAR mute gate and the debug WAV
 * subscription. What is NOT: any real engine, energy gating (that belongs to
 * the backend slice; here the FAKE backend does it) and on-device latency.
 */
class CaptionPipelineTest {

    private class FakeCaptionBackend(
        private val sink: CaptionSink,
        override val id: TranscriptionBackendId = TranscriptionBackendId.MOONSHINE,
    ) : Transcriber {
        val pushed = AtomicInteger(0)
        val pushedSamples = AtomicInteger(0)
        private var nearUtterance = 100L
        private var farUtterance = 200L
        private var nearRevision = 0
        private var farRevision = 0

        override fun isAvailable(): BackendAvailability = BackendAvailability(id, true, null)
        override fun start() {}
        override fun stop() {}

        override fun pushPcm(chunk: PcmChunk) {
            pushed.incrementAndGet()
            pushedSamples.addAndGet(chunk.sampleCount)
            if (chunk.samples.all { it == 0.toShort() }) return // backend-side energy gate
            when (chunk.direction) {
                PcmTapDirection.NEAR -> {
                    val key = CaptionKey(chunk.generation, chunk.direction, nearUtterance, nearRevision, chunk.capturedAtMs)
                    nearRevision++
                    if (nearRevision < 3) {
                        sink.onPartial(key, "mic partial $nearRevision")
                    } else {
                        sink.onFinal(key, "mic phrase")
                        nearUtterance++
                        nearRevision = 0
                    }
                }
                PcmTapDirection.FAR -> {
                    val key = CaptionKey(chunk.generation, chunk.direction, farUtterance, farRevision, chunk.capturedAtMs)
                    farRevision++
                    if (farRevision < 2) {
                        sink.onPartial(key, "remote partial")
                    } else {
                        sink.onFinal(key, "remote phrase")
                        farUtterance++
                        farRevision = 0
                    }
                }
            }
        }
    }

    private class Harness(
        val pipeline: CaptionPipeline,
        val backend: FakeCaptionBackend,
        val store: CaptionSink,
        val live: CopyOnWriteArrayList<LiveCaptions>,
        val finalized: CopyOnWriteArrayList<org.evensteven.phone.model.ClosedTranscript?>,
    )

    private fun harness(wav: PcmChunkSink? = null): Harness {
        val backendRef = AtomicReference<FakeCaptionBackend>()
        val storeRef = AtomicReference<CaptionSink>()
        val live = CopyOnWriteArrayList<LiveCaptions>()
        val finalized = CopyOnWriteArrayList<org.evensteven.phone.model.ClosedTranscript?>()
        val pipeline = CaptionPipeline(
            callKey = "callA",
            connectElapsedMs = 0L,
            initialGeneration = 1L,
            backendFactory = { backendContext ->
                storeRef.set(backendContext.sink)
                listOf(FakeCaptionBackend(backendContext.sink).also { backendRef.set(it) })
            },
            onLiveCaptions = { live.add(it) },
            nowMs = { System.nanoTime() / 1_000_000 },
            debugWavSink = wav,
            drainPollMs = 2,
            onFinalized = { finalized.add(it) },
        )
        return Harness(pipeline, backendRef.get(), storeRef.get(), live, finalized)
    }

    private fun waitUntil(timeoutMs: Long = 5000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(2)
        }
        assertTrue("condition not reached within $timeoutMs ms", condition())
    }

    private fun feedTone(pipeline: CaptionPipeline, direction: PcmTapDirection, frames: Int) {
        val samples = ShortArray(frames) { i -> ((i % 40) * 800 - 16000).toShort() }
        pipeline.onPcmFrames("callA", direction, samples, 8000)
    }

    private fun close(h: Harness) {
        h.pipeline.stop()
        assertTrue("pipeline did not close", h.pipeline.awaitClosed(5000))
    }

    @Test
    fun drainsToPushBackendAt16kAndFeedsDebugWavSink() {
        val wavChunks = CopyOnWriteArrayList<PcmChunk>()
        val h = harness(wav = { chunk -> wavChunks.add(chunk) })
        h.pipeline.start()
        try {
            repeat(12) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) } // 12 x 100 ms at 8k
            waitUntil { h.pipeline.telemetry(PcmTapDirection.NEAR).consumedSamples >= 9600 }
            // 8k -> 16k doubles the sample count.
            waitUntil { h.backend.pushedSamples.get() >= 19200 }
            assertTrue("debug WAV sink must see the same 16k drain", wavChunks.isNotEmpty())
            assertTrue(wavChunks.all { it.samples.isNotEmpty() })
        } finally {
            close(h)
        }
    }

    @Test
    fun bothLegsAreIndependentAndCaptionsLandPerDirection() {
        val h = harness()
        h.pipeline.start()
        try {
            feedTone(h.pipeline, PcmTapDirection.NEAR, 1600)
            feedTone(h.pipeline, PcmTapDirection.FAR, 1600)
            waitUntil { h.pipeline.telemetry(PcmTapDirection.NEAR).consumedSamples >= 1600 }
            waitUntil { h.pipeline.telemetry(PcmTapDirection.FAR).consumedSamples >= 1600 }
            waitUntil {
                val segs = h.pipeline.snapshotCaptions().segments.filter { it.kind == CaptionKind.FINAL }
                segs.any { it.direction.name == "NEAR" } && segs.any { it.direction.name == "FAR" }
            }
            val finals = h.pipeline.snapshotCaptions().segments.filter { it.kind == CaptionKind.FINAL }
            val near = finals.filter { it.direction.name == "NEAR" }.map { it.text }
            val far = finals.filter { it.direction.name == "FAR" }.map { it.text }
            assertTrue("near finals all belong to NEAR: $near", near.isNotEmpty() && near.all { it == "mic phrase" })
            assertTrue("far finals all belong to FAR: $far", far.isNotEmpty() && far.all { it == "remote phrase" })
        } finally {
            close(h)
        }
    }

    @Test
    fun silentAudioPassesThroughTheQueueButBackendEnergyGateProducesNoText() {
        val h = harness()
        h.pipeline.start()
        try {
            repeat(10) { h.pipeline.onPcmFrames("callA", PcmTapDirection.NEAR, ShortArray(800), 8000) }
            waitUntil { h.backend.pushed.get() >= 3 }
            // The queue has no energy gate: silent chunks reach the backend.
            assertTrue(h.backend.pushed.get() > 0)
            val live = h.pipeline.snapshotCaptions()
            assertTrue(
                "backend-side gate must produce no text for silence",
                live.segments.isEmpty() && live.partials.isEmpty(),
            )
        } finally {
            close(h)
        }
    }

    @Test
    fun nearMuteGateStopsEnqueueWhileFarKeepsFlowing() {
        val h = harness()
        h.pipeline.start()
        try {
            h.pipeline.setNearMuted(true)
            repeat(8) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            repeat(8) { feedTone(h.pipeline, PcmTapDirection.FAR, 800) }
            waitUntil { h.pipeline.telemetry(PcmTapDirection.FAR).consumedSamples >= 6400 }
            assertEquals(
                "muted NEAR audio must never be enqueued",
                0,
                h.pipeline.telemetry(PcmTapDirection.NEAR).consumedSamples,
            )
            assertTrue(h.pipeline.telemetry(PcmTapDirection.NEAR).mutedSkippedSamples >= 6400)
            h.pipeline.setNearMuted(false)
            feedTone(h.pipeline, PcmTapDirection.NEAR, 800)
            waitUntil { h.pipeline.telemetry(PcmTapDirection.NEAR).consumedSamples >= 800 }
        } finally {
            close(h)
        }
    }

    @Test
    fun staleGenerationEventsAreDroppedAfterBoundary() {
        val h = harness()
        h.pipeline.start()
        try {
            feedTone(h.pipeline, PcmTapDirection.NEAR, 1600)
            waitUntil { h.pipeline.telemetry(PcmTapDirection.NEAR).consumedSamples >= 1600 }
            waitUntil { h.pipeline.snapshotCaptions().segments.isNotEmpty() }
            val before = h.pipeline.snapshotCaptions().segments.size
            h.pipeline.setGeneration(99L)
            h.store.onFinal(CaptionKey(1L, PcmTapDirection.NEAR, 12345L, 0, 0L), "late old-generation final")
            assertEquals(before, h.pipeline.snapshotCaptions().segments.size)
        } finally {
            close(h)
        }
    }

    @Test
    fun stopClosesPipelineAndDropsEverythingAfter() {
        val h = harness()
        h.pipeline.start()
        feedTone(h.pipeline, PcmTapDirection.NEAR, 1600)
        h.pipeline.stop()
        assertTrue(h.pipeline.awaitClosed(5000))
        val afterStop = h.backend.pushed.get()
        feedTone(h.pipeline, PcmTapDirection.NEAR, 800)
        Thread.sleep(50)
        assertEquals(afterStop, h.backend.pushed.get())
        assertFalse(h.pipeline.isRunning)
    }

    @Test
    fun stopFinalizesTranscriptWithMetadataAfterTheBoundedDrain() {
        // DESIGN-C 5.3: the finished transcript (segments + per-call metadata)
        // is handed over exactly once, after the drain, before awaitClosed.
        val h = harness()
        h.pipeline.start()
        repeat(12) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
        waitUntil { h.pipeline.snapshotCaptions().segments.isNotEmpty() }
        close(h)

        val transcript = h.finalized.single()
        assertNotNull(transcript)
        transcript!!
        assertTrue(transcript.segments.isNotEmpty())
        assertTrue(transcript.segments.all { it.kind == CaptionKind.FINAL })
        // AUTO was requested (no explicit engine) and Moonshine really bound.
        assertEquals("AUTO", transcript.meta.requested)
        assertEquals(TranscriptionBackendId.MOONSHINE.name, transcript.meta.actual)
        assertEquals(null, transcript.meta.fallbackReason)
        assertEquals(null, transcript.meta.evidence)
        assertEquals(null, transcript.meta.rtfSummary)
        assertEquals(0, transcript.meta.gapCount)
        assertEquals(transcript.segments.size, transcript.meta.segmentCount)
        assertFalse(transcript.meta.truncated)
        // seq is re-based in capture order.
        assertEquals(transcript.segments.indices.map { it.toLong() }, transcript.segments.map { it.seq })
    }

    // #834: the one engine-identity log line is category-only and honest
    // about test doubles - a fake never claims a product engine name.
    @Test
    fun engineLogNameIsHonestForRealFakeAndAbsentBackends() {
        class FakeNamedTranscriber : Transcriber {
            override val id: TranscriptionBackendId = TranscriptionBackendId.MOONSHINE
            override fun isAvailable(): BackendAvailability = BackendAvailability(id, true, null)
            override fun start() {}
            override fun stop() {}
            override fun pushPcm(chunk: PcmChunk) {}
        }

        assertEquals("NONE", captionEngineLogName(null))
        // A test double named *Fake* reports FAKE, not the id it declares.
        assertEquals("FAKE", captionEngineLogName(FakeNamedTranscriber()))
        // A production backend reports its real backend id.
        val real = object : Transcriber {
            override val id: TranscriptionBackendId = TranscriptionBackendId.MLKIT_BASIC
            override fun isAvailable(): BackendAvailability = BackendAvailability(id, true, null)
            override fun start() {}
            override fun stop() {}
            override fun pushPcm(chunk: PcmChunk) {}
        }
        assertEquals("MLKIT_BASIC", captionEngineLogName(real))
    }
}
