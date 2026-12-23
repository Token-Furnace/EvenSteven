package org.evensteven.phone.service

import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.LegRtfSnapshot
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.RtfSnapshot
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.remotecontrol.EvenStevenEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #834 RTF telemetry wiring: a backend that measures RTF has its call-to-date
 * snapshot persisted into [org.evensteven.phone.model.TranscriptMeta.rtfSummary]
 * at finalize (exact format), and engine_stalled caption events carry it -
 * while ML Kit (no RTF concept) and text events stay honestly null.
 */
class RtfTelemetryWiringTest {

    private class RtfBackend(
        private val sink: CaptionSink,
        override val id: TranscriptionBackendId = TranscriptionBackendId.MOONSHINE,
        @Volatile var snapshot: RtfSnapshot? = null,
        /** A real backend may release its counters in stop(): the pipeline must read first. */
        private val clearOnStop: Boolean = false,
    ) : Transcriber {
        private var nearUtterance = 100L
        private var nearRevision = 0
        private var lastEmittedMs = 0L

        /** Emits a keep-up gap (-> engine_stalled event) after the next final. */
        @Volatile
        var stallAfterFinal = false

        override fun isAvailable(): BackendAvailability = BackendAvailability(id, true, null)
        override fun start() {}
        override fun stop() {
            if (clearOnStop) snapshot = null
        }

        override fun rtfSnapshot(): RtfSnapshot? = snapshot

        override fun pushPcm(chunk: PcmChunk) {
            if (chunk.samples.all { it == 0.toShort() }) return // backend-side energy gate
            lastEmittedMs = maxOf(lastEmittedMs, chunk.capturedAtMs)
            val key = CaptionKey(
                chunk.generation, chunk.direction, nearUtterance, nearRevision, chunk.capturedAtMs,
            )
            if (chunk.direction == PcmTapDirection.NEAR) {
                nearRevision++
                if (nearRevision < 3) {
                    sink.onPartial(key, "mic partial")
                } else {
                    sink.onFinal(key, "mic phrase")
                    nearUtterance++
                    nearRevision = 0
                    if (stallAfterFinal) {
                        stallAfterFinal = false
                        // The drain's interpolated capture timestamps can jitter
                        // backwards between chunks and the store rejects a GAP
                        // older than the last accepted event; this synthetic
                        // backend keeps its gap key monotonic.
                        sink.onGap(key.copy(capturedAtMs = lastEmittedMs), "keep_up")
                    }
                }
            } else {
                sink.onFinal(key, "remote phrase")
            }
        }
    }

    /** A backend with no RTF concept (the ML Kit shape): it never overrides rtfSnapshot(). */
    private class NoRtfBackend(
        private val sink: CaptionSink,
        override val id: TranscriptionBackendId = TranscriptionBackendId.MLKIT_BASIC,
    ) : Transcriber {
        private var utterance = 500L

        override fun isAvailable(): BackendAvailability = BackendAvailability(id, true, null)
        override fun start() {}
        override fun stop() {}

        override fun pushPcm(chunk: PcmChunk) {
            if (chunk.samples.all { it == 0.toShort() }) return
            sink.onFinal(
                CaptionKey(chunk.generation, chunk.direction, utterance++, 0, chunk.capturedAtMs),
                "mlkit phrase",
            )
        }
    }

    private class Harness(
        val pipeline: CaptionPipeline,
        val events: CopyOnWriteArrayList<EvenStevenEvent.Caption>,
        val finalized: CopyOnWriteArrayList<ClosedTranscript?>,
    )

    private fun bothLegsMeasured(): RtfSnapshot = RtfSnapshot(
        near = LegRtfSnapshot(
            passes = 4, audioSec = 0.32, wallSec = 0.16, rtf = 0.5, p50 = 0.5, p95 = 0.6, max = 0.7,
        ),
        far = LegRtfSnapshot(
            passes = 2, audioSec = 0.16, wallSec = 0.08, rtf = 0.5, p50 = 0.4, p95 = 0.5, max = 0.5,
        ),
    )

    private fun harness(
        initialCaptionsOn: Boolean = true,
        clearOnStop: Boolean = false,
        stallAfterFinal: Boolean = false,
        backendFactory: ((CaptionSink) -> Transcriber)? = null,
    ): Harness {
        val events = CopyOnWriteArrayList<EvenStevenEvent.Caption>()
        val finalized = CopyOnWriteArrayList<ClosedTranscript?>()
        val pipeline = CaptionPipeline(
            callKey = "callA",
            connectElapsedMs = 0L,
            initialGeneration = 1L,
            backendFactory = { context ->
                listOf(
                    backendFactory?.invoke(context.sink) ?: RtfBackend(
                        context.sink,
                        snapshot = bothLegsMeasured(),
                        clearOnStop = clearOnStop,
                    ).also { it.stallAfterFinal = stallAfterFinal },
                )
            },
            onCaptionEvent = { events.add(it) },
            onFinalized = { finalized.add(it) },
            nowMs = { System.nanoTime() / 1_000_000 },
            drainPollMs = 2,
            initialCaptionsOn = initialCaptionsOn,
        )
        return Harness(pipeline, events, finalized)
    }

    private fun feedTone(pipeline: CaptionPipeline, direction: PcmTapDirection, frames: Int) {
        val samples = ShortArray(frames) { i -> ((i % 40) * 800 - 16000).toShort() }
        pipeline.onPcmFrames("callA", direction, samples, 8000)
    }

    private fun waitUntil(
        timeoutMs: Long = 5000,
        detail: () -> Any = { "" },
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(2)
        }
        assertTrue("condition not reached within $timeoutMs ms: ${detail()}", condition())
    }

    private fun close(h: Harness) {
        h.pipeline.stop()
        assertTrue("pipeline did not close", h.pipeline.awaitClosed(5000))
    }

    // ------------------------------------------------------------------
    // Format (the documented spec, exact strings)
    // ------------------------------------------------------------------

    @Test
    fun summaryFormatIsExact() {
        val near = LegRtfSnapshot(
            passes = 4, audioSec = 0.32, wallSec = 0.16, rtf = 0.5, p50 = 0.5, p95 = 0.6, max = 0.7,
        )
        val far = LegRtfSnapshot(
            passes = 2, audioSec = 0.16, wallSec = 0.08, rtf = 0.5, p50 = 0.4, p95 = 0.5, max = 0.5,
        )
        assertEquals(
            "near:n=4 audio=0.320 wall=0.160 rtf=0.500 p50=0.500 p95=0.600 max=0.700; " +
                "far:n=2 audio=0.160 wall=0.080 rtf=0.500 p50=0.400 p95=0.500 max=0.500; combined=1.000",
            formatRtfSummary(RtfSnapshot(near = near, far = far)),
        )
        // One leg: no far section, and no combined without both legs.
        assertEquals(
            "near:n=4 audio=0.320 wall=0.160 rtf=0.500 p50=0.500 p95=0.600 max=0.700",
            formatRtfSummary(RtfSnapshot(near = near)),
        )
        // A zero-pass leg is not a measurement: no section, no combined.
        val zeroPass = LegRtfSnapshot(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        assertEquals(
            "near:n=4 audio=0.320 wall=0.160 rtf=0.500 p50=0.500 p95=0.600 max=0.700",
            formatRtfSummary(RtfSnapshot(near = near, far = zeroPass)),
        )
        // Nothing measured is null, never a zero.
        assertNull(formatRtfSummary(null))
        assertNull(formatRtfSummary(RtfSnapshot()))
        assertNull(formatRtfSummary(RtfSnapshot(near = zeroPass)))
    }

    // ------------------------------------------------------------------
    // Persistence at finalize
    // ------------------------------------------------------------------

    @Test
    fun finalizePersistsTheExactRtfSummaryAndReadsItBeforeStop() {
        // clearOnStop proves the read happens while the backend is still bound.
        val h = harness(clearOnStop = true)
        h.pipeline.start()
        repeat(6) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
        waitUntil { h.pipeline.snapshotCaptions().segments.isNotEmpty() }
        close(h)
        val meta = h.finalized.single()!!.meta
        assertEquals(
            "near:n=4 audio=0.320 wall=0.160 rtf=0.500 p50=0.500 p95=0.600 max=0.700; " +
                "far:n=2 audio=0.160 wall=0.080 rtf=0.500 p50=0.400 p95=0.500 max=0.500; combined=1.000",
            meta.rtfSummary,
        )
    }

    @Test
    fun backendWithoutRtfKeepsMetaNull() {
        val h = harness(backendFactory = { sink -> NoRtfBackend(sink) })
        h.pipeline.start()
        repeat(6) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
        waitUntil { h.pipeline.snapshotCaptions().segments.isNotEmpty() }
        close(h)
        assertNull(h.finalized.single()!!.meta.rtfSummary)
    }

    @Test
    fun emptySnapshotKeepsMetaNull() {
        val h = harness(backendFactory = { sink -> RtfBackend(sink, snapshot = RtfSnapshot()) })
        h.pipeline.start()
        repeat(6) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
        waitUntil { h.pipeline.snapshotCaptions().segments.isNotEmpty() }
        close(h)
        assertNull(h.finalized.single()!!.meta.rtfSummary)
    }

    @Test
    fun captionsOffNeverPersistsRtf() {
        val h = harness(initialCaptionsOn = false)
        h.pipeline.start()
        repeat(20) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
        Thread.sleep(100)
        close(h)
        // The captions-off rule stays intact: no transcript row at all,
        // even though the backend would report an RTF snapshot.
        assertNull(h.finalized.single())
    }

    // ------------------------------------------------------------------
    // Caption events
    // ------------------------------------------------------------------

    @Test
    fun engineStalledCarriesLegRtfAndTextEventsStayNull() {
        val h = harness(stallAfterFinal = true)
        h.pipeline.start()
        try {
            repeat(6) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            // Stage 1: the text path (proven in CaptionPipelineEventStreamTest).
            waitUntil(detail = { h.events }) {
                h.events.any { it.kind == EvenStevenEvent.Caption.KIND_FINAL }
            }
            // Stage 2: the keep-up gap the backend emitted right after it.
            waitUntil(detail = { h.events }) {
                h.events.any { it.kind == EvenStevenEvent.Caption.KIND_ENGINE_STALLED }
            }
            val stalled = h.events.first { it.kind == EvenStevenEvent.Caption.KIND_ENGINE_STALLED }
            assertEquals("near", stalled.side)
            assertEquals("keep_up", stalled.reason)
            assertEquals(0.5f, stalled.rtf!!, 1e-6f)
            val final = h.events.first { it.kind == EvenStevenEvent.Caption.KIND_FINAL }
            assertNull("a text event is not an RTF measurement", final.rtf)
            val partial = h.events.first { it.kind == EvenStevenEvent.Caption.KIND_PARTIAL }
            assertNull(partial.rtf)
        } finally {
            close(h)
        }
    }

    @Test
    fun engineWideStallCarriesCombinedRtf() {
        val h = harness()
        h.pipeline.start()
        try {
            // The store's engine-wide stalled event (side null) comes from the
            // decoder-state boundary, no audio timing involved.
            h.pipeline.setCaptionState(org.evensteven.phone.model.CaptionsState.UNAVAILABLE)
            waitUntil(detail = { h.events }) {
                h.events.any { it.kind == EvenStevenEvent.Caption.KIND_ENGINE_STALLED }
            }
            val stalled = h.events.first { it.kind == EvenStevenEvent.Caption.KIND_ENGINE_STALLED }
            assertNull(stalled.side)
            assertEquals(1.0f, stalled.rtf!!, 1e-6f) // near 0.5 + far 0.5
        } finally {
            close(h)
        }
    }

    @Test
    fun engineStalledWithoutRtfStaysNull() {
        val h = harness(
            backendFactory = { sink ->
                RtfBackend(sink, id = TranscriptionBackendId.MLKIT_BASIC).also { it.stallAfterFinal = true }
            },
        )
        h.pipeline.start()
        try {
            repeat(6) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            waitUntil(detail = { h.events }) {
                h.events.any { it.kind == EvenStevenEvent.Caption.KIND_FINAL }
            }
            waitUntil(detail = { h.events }) {
                h.events.any { it.kind == EvenStevenEvent.Caption.KIND_ENGINE_STALLED }
            }
            assertNull(h.events.first { it.kind == EvenStevenEvent.Caption.KIND_ENGINE_STALLED }.rtf)
        } finally {
            close(h)
        }
    }
}
