package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmChunkSink
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.UnavailableReason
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
        private val available: Boolean = true,
    ) : Transcriber {
        val pushed = AtomicInteger(0)
        val pushedSamples = AtomicInteger(0)
        private var nearUtterance = 100L
        private var farUtterance = 200L
        private var nearRevision = 0
        private var farRevision = 0

        override fun isAvailable(): BackendAvailability =
            BackendAvailability(id, available, if (available) null else "engine not bundled in this build")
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

    private fun harness(wav: PcmChunkSink? = null, available: Boolean = true): Harness {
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
                listOf(FakeCaptionBackend(backendContext.sink, available = available).also { backendRef.set(it) })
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
    fun unavailableEngineLeavesCaptionsInUnavailableState() {
        val h = harness(available = false)
        h.pipeline.start()
        try {
            waitUntil { h.live.isNotEmpty() && h.live.last().state == CaptionsState.UNAVAILABLE }
            assertEquals(CaptionsState.UNAVAILABLE, h.pipeline.snapshotCaptions().state)
        } finally {
            close(h)
        }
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
            // #1041: setGeneration is a boundary and finalizes any open partial
            // (speech spoken before the boundary) into a FINAL segment, so the
            // baseline must be taken AFTER the boundary call, not before it.
            // The late old-generation final that follows is still dropped by the
            // stale-generation gate and must add no segment.
            h.pipeline.setGeneration(99L)
            val afterBoundary = h.pipeline.snapshotCaptions().segments.size
            h.store.onFinal(CaptionKey(1L, PcmTapDirection.NEAR, 12345L, 0, 0L), "late old-generation final")
            assertEquals("late old-generation final must add no segment", afterBoundary, h.pipeline.snapshotCaptions().segments.size)
        } finally {
            close(h)
        }
    }

    /**
     * #834 K19 bar: captions OFF mid-call stops recording AT ONCE - even a
     * backend that mints its key at emit time (current generation) can add no
     * visible segment, no partial, no gap, and no persisted segment - and the
     * next ON resumes cleanly under a new generation without resurrecting the
     * post-off text.
     */
    @Test
    fun offMidCallStopsRecordingAtOnceAndOnResumesCleanly() {
        val h = harness()
        h.pipeline.start()
        try {
            feedTone(h.pipeline, PcmTapDirection.NEAR, 1600)
            waitUntil { h.pipeline.snapshotCaptions().segments.isNotEmpty() }
            // OFF, in the coordinator's order: new generation, then the gate.
            h.pipeline.setGeneration(99L)
            // #1041: the generation boundary is part of OFF and finalizes the
            // pre-off open line into a FINAL segment before the gate closes, so
            // the baseline is taken after setGeneration and before the gate and
            // the post-off emissions: it includes that intentional pre-off
            // final, and every post-off emission below must still add nothing.
            val segmentsBeforeOff = h.pipeline.snapshotCaptions().segments.size
            h.pipeline.setCaptionsOn(false)
            Thread.sleep(50)
            val pushedAtOff = h.backend.pushed.get()
            // Worst-case backend: emits with the CURRENT generation after off.
            h.store.onPartial(CaptionKey(99L, PcmTapDirection.NEAR, 9001L, 0, 0L), "post-off partial")
            h.store.onFinal(CaptionKey(99L, PcmTapDirection.NEAR, 9002L, 0, 0L), "post-off speech")
            h.store.onGap(CaptionKey(99L, PcmTapDirection.FAR, 0L, 0, 0L), "overflow")
            val afterOff = h.pipeline.snapshotCaptions()
            assertEquals("no new segment after off", segmentsBeforeOff, afterOff.segments.size)
            assertTrue("no partial survives off", afterOff.partials.isEmpty())
            assertTrue(afterOff.segments.none { it.text.contains("post-off") })
            val liveUpdatesAtOff = h.live.size
            // No new PCM reaches the backend either (the drain keeps running
            // only for the WAV tap).
            repeat(4) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            Thread.sleep(80)
            assertEquals("backend must see no PCM after off", pushedAtOff, h.backend.pushed.get())
            // ON again: fresh generation, captions flow, nothing old returns.
            h.pipeline.setGeneration(100L)
            h.pipeline.setCaptionsOn(true)
            // Reused engine utterance id (100 was the fake's first NEAR id):
            // generation-scoped maps give it a NEW local id instead of
            // dropping it as already-closed.
            h.store.onPartial(CaptionKey(100L, PcmTapDirection.NEAR, 100L, 0, 0L), "resume reused id")
            assertTrue(
                "resume reused id",
                h.pipeline.snapshotCaptions().partials.values.any { it.text == "resume reused id" },
            )
            repeat(6) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            waitUntil { h.pipeline.snapshotCaptions().segments.size > segmentsBeforeOff }
            assertTrue(h.pipeline.snapshotCaptions().segments.none { it.text.contains("post-off") })
            assertTrue("UI updates resume after on", h.live.size > liveUpdatesAtOff)
        } finally {
            close(h)
        }
        val persisted = h.finalized.single()?.segments.orEmpty()
        assertTrue("persisted transcript must not carry post-off text",
            persisted.none { it.text.contains("post-off") })
        assertTrue("pre-off and resumed finals are persisted", persisted.isNotEmpty())
    }

    /**
     * #834 K19 interplay: with captions OFF but the debug WAV tap ON, PCM
     * still drains to the WAV sink while the caption store stays closed.
     */
    @Test
    fun offKeepsTheDebugWavTapAliveWithoutStoringCaptions() {
        val wavChunks = CopyOnWriteArrayList<PcmChunk>()
        val h = harness(wav = { chunk -> wavChunks.add(chunk) })
        h.pipeline.start()
        try {
            h.pipeline.setGeneration(99L)
            h.pipeline.setCaptionsOn(false)
            feedTone(h.pipeline, PcmTapDirection.NEAR, 1600)
            waitUntil { h.pipeline.telemetry(PcmTapDirection.NEAR).consumedSamples >= 1600 }
            waitUntil { wavChunks.isNotEmpty() }
            assertTrue(
                "captions off must store nothing even while the WAV tap drains",
                h.pipeline.snapshotCaptions().segments.isEmpty(),
            )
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

    // With no usable speech backend the listener called itself instead of the
    // pipeline's callback: endless recursion on the main thread, the app froze
    // in the call and Android ended it (ANR).
    @Test(timeout = 20_000)
    fun noBackendReportsUnavailableOnceInsteadOfRecursing() {
        val reasons = CopyOnWriteArrayList<UnavailableReason>()
        val pipeline = CaptionPipeline(
            callKey = "callA",
            connectElapsedMs = 0L,
            initialGeneration = 1L,
            backendFactory = { emptyList() },
            onLiveCaptions = {},
            nowMs = { System.nanoTime() / 1_000_000 },
            onUnavailable = { reasons.add(it) },
        )
        pipeline.start()
        try {
            assertEquals(listOf<UnavailableReason>(UnavailableReason.AllBackends), reasons.toList())
        } finally {
            pipeline.stop()
        }
    }
}
