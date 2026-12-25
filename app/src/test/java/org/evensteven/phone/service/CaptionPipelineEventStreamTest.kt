package org.evensteven.phone.service

import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.remotecontrol.EvenStevenEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #834 caption event stream end to end through the real pipeline + store:
 * text events carry the bound engine, the audio-health detector alarms on
 * sustained speech without text, and captions off silences everything.
 */
class CaptionPipelineEventStreamTest {

    private class ScriptedBackend(
        private val sink: CaptionSink,
        override val id: TranscriptionBackendId = TranscriptionBackendId.MOONSHINE,
        private val available: Boolean = true,
        private val emitText: Boolean = true,
        private val onChunk: (PcmChunk, CaptionSink) -> Unit = { _, _ -> },
    ) : Transcriber {
        private var nearUtterance = 100L
        private var nearRevision = 0

        override fun isAvailable(): BackendAvailability =
            BackendAvailability(id, available, if (available) null else "scripted unavailable")

        override fun start() {}
        override fun stop() {}

        override fun pushPcm(chunk: PcmChunk) {
            onChunk(chunk, sink)
            if (emitText && chunk.direction == PcmTapDirection.NEAR && chunk.samples.any { it != 0.toShort() }) {
                val key = CaptionKey(chunk.generation, chunk.direction, nearUtterance, nearRevision, chunk.capturedAtMs)
                nearRevision++
                if (nearRevision < 3) sink.onPartial(key, "mic partial $nearRevision")
                else {
                    sink.onFinal(key, "mic phrase")
                    nearUtterance++
                    nearRevision = 0
                }
            }
        }
    }


    /**
     * Backend whose async availability probe is pending at [start] and flips to
     * available later, exercising the deferred AUTO bind. It exposes a cached
     * peek verdict so the drain-thread retry (and the probe callback, when
     * [notifyListener]) can bind without a blocking probe.
     */
    private class DeferredBackend(
        private val sink: CaptionSink,
        override val id: TranscriptionBackendId = TranscriptionBackendId.MOONSHINE,
        private val emitText: Boolean = true,
        private val notifyListener: Boolean = false,
        listener: TranscriptionListener? = null,
    ) : Transcriber {
        @Volatile
        var available: Boolean = false
        @Volatile
        var probeResolved: Boolean = false

        private val listenerRef: TranscriptionListener? = listener
        private var nearUtterance = 100L
        private var nearRevision = 0

        override fun isAvailable(): BackendAvailability = when {
            probeResolved && available -> BackendAvailability(id, true, null)
            probeResolved -> BackendAvailability(id, false, "scripted unavailable")
            else -> BackendAvailability(id, false, "probe pending", pending = true)
        }

        override fun peekAvailability(): BackendAvailability? =
            // No cached fact before the probe resolves; after that the engine's
            // drain-thread retry can read the verdict without blocking.
            if (probeResolved) isAvailable() else null

        override val availabilityPeekSupported: Boolean get() = true

        override fun start() {}
        override fun stop() {}

        override fun pushPcm(chunk: PcmChunk) {
            if (!emitText) return
            if (chunk.direction != PcmTapDirection.NEAR) return
            if (chunk.samples.none { it != 0.toShort() }) return
            val key = CaptionKey(chunk.generation, chunk.direction, nearUtterance, nearRevision, chunk.capturedAtMs)
            nearRevision++
            if (nearRevision < 3) sink.onPartial(key, "mic partial $nearRevision")
            else {
                sink.onFinal(key, "mic phrase")
                nearUtterance++
                nearRevision = 0
            }
        }

        /** Resolves the async probe; optionally delivers the engine callback. */
        fun resolve() {
            available = true
            probeResolved = true
            if (notifyListener) listenerRef?.onBackendAvailabilityChanged(id)
        }
    }

    private class Harness(
        val pipeline: CaptionPipeline,
        val events: CopyOnWriteArrayList<StevenCaptionEvent>,
        val backend: ScriptedBackend,
    ) {
        fun captionEvents(): List<StevenCaptionEvent> = events
    }

    private fun harness(
        initialCaptionsOn: Boolean = true,
        available: Boolean = true,
        emitText: Boolean = true,
        onChunk: (PcmChunk, CaptionSink) -> Unit = { _, _ -> },
    ): Harness {
        val events = CopyOnWriteArrayList<StevenCaptionEvent>()
        var backendRef: ScriptedBackend? = null
        val pipeline = CaptionPipeline(
            callKey = "callA",
            connectElapsedMs = 0L,
            initialGeneration = 1L,
            backendFactory = { context ->
                ScriptedBackend(
                    context.sink,
                    available = available,
                    emitText = emitText,
                    onChunk = onChunk,
                )
                    .also { backendRef = it }
                    .let { listOf(it) }
            },
            onCaptionEvent = { events.add(it) },
            nowMs = { System.nanoTime() / 1_000_000 },
            drainPollMs = 2,
            initialCaptionsOn = initialCaptionsOn,
        )
        return Harness(pipeline, events, backendRef!!)
    }

    private class DeferredHarness(
        val pipeline: CaptionPipeline,
        val events: CopyOnWriteArrayList<StevenCaptionEvent>,
        val backend: DeferredBackend,
    ) {
        fun captionEvents(): List<StevenCaptionEvent> = events
    }

    private fun deferredHarness(
        notifyListener: Boolean,
        emitText: Boolean = true,
    ): DeferredHarness {
        val events = CopyOnWriteArrayList<StevenCaptionEvent>()
        var backendRef: DeferredBackend? = null
        val pipeline = CaptionPipeline(
            callKey = "callA",
            connectElapsedMs = 0L,
            initialGeneration = 1L,
            backendFactory = { context ->
                val backend = DeferredBackend(
                    context.sink,
                    emitText = emitText,
                    notifyListener = notifyListener,
                    listener = context.listener,
                )
                backendRef = backend
                listOf(backend)
            },
            onCaptionEvent = { events.add(it) },
            nowMs = { System.nanoTime() / 1_000_000 },
            drainPollMs = 2,
        )
        return DeferredHarness(pipeline, events, backendRef!!)
    }

    private fun feedTone(pipeline: CaptionPipeline, direction: PcmTapDirection, frames: Int) {
        val samples = ShortArray(frames) { i -> (((i % 40) - 20) * 800).toShort() }
        pipeline.onPcmFrames("callA", direction, samples, 8000)
    }

    private fun waitUntil(timeoutMs: Long = 5000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(2)
        }
        assertTrue("condition not reached within $timeoutMs ms", condition())
    }

    private fun close(h: Harness) {
        h.pipeline.stop()
        assertTrue("pipeline did not close", h.pipeline.awaitClosed(5000))
    }

    private fun close(h: DeferredHarness) {
        h.pipeline.stop()
        assertTrue("pipeline did not close", h.pipeline.awaitClosed(5000))
    }

    @Test
    fun acceptedCaptionsAreMirroredWithEngineAndSide() {
        val h = harness()
        h.pipeline.start()
        try {
            repeat(6) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            waitUntil { h.events.any { it.kind == EvenStevenEvent.Caption.KIND_FINAL } }
            val partial = h.events.first { it.kind == EvenStevenEvent.Caption.KIND_PARTIAL }
            val final = h.events.first { it.kind == EvenStevenEvent.Caption.KIND_FINAL }
            assertEquals("near", partial.side)
            assertEquals("MOONSHINE", partial.engine)
            assertEquals("MOONSHINE", final.engine)
            assertEquals("mic phrase", final.text)
            assertEquals("callA", final.call)
        } finally {
            close(h)
        }
    }

    @Test
    fun sustainedSpeechWithoutTextAlarmsOnce() {
        // A backend that consumes loud audio but never produces text.
        val h = harness(emitText = false)
        h.pipeline.start()
        try {
            // Feed ~3.1 s in small batches, paced by the drain: the 1.5 s tap
            // ring would otherwise overflow and drop most of the speech.
            var fed = 0
            while (fed < 35) {
                repeat(5) {
                    feedTone(h.pipeline, PcmTapDirection.NEAR, 800)
                    fed++
                }
                waitUntil { h.pipeline.telemetry(PcmTapDirection.NEAR).consumedSamples >= fed * 800L }
            }
            waitUntil { h.events.any { it.kind == EvenStevenEvent.Caption.KIND_SPEECH_NO_TEXT } }
            val alarm = h.events.first { it.kind == EvenStevenEvent.Caption.KIND_SPEECH_NO_TEXT }
            assertEquals("near", alarm.side)
            assertNotNull(alarm.rmsDbfs)
            assertTrue(alarm.rmsDbfs!! > -45f)
            assertNotNull(alarm.startMs)
            assertNotNull(alarm.endMs)
            assertEquals(1, h.events.count { it.kind == EvenStevenEvent.Caption.KIND_SPEECH_NO_TEXT })
        } finally {
            close(h)
        }
    }

    @Test
    fun captionsOff_emitsNoCaptionEvents() {
        val h = harness(initialCaptionsOn = false)
        h.pipeline.start()
        try {
            repeat(20) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            Thread.sleep(150)
            assertTrue("no caption events while off: ${h.events}", h.events.isEmpty())
        } finally {
            close(h)
        }
    }

    @Test
    fun unavailableBackendReportsAStall() {
        val h = harness(available = false)
        h.pipeline.start()
        try {
            // The engine reports the skipped backend first, then AllBackends.
            waitUntil { h.events.any { it.reason == "all_backends" } }
            assertTrue(h.events.any { it.kind == EvenStevenEvent.Caption.KIND_ENGINE_STALLED })
            assertTrue(h.events.any { it.reason == "unavailable_moonshine" })
        } finally {
            close(h)
        }
    }

    @Test
    fun seamGapBecomesAGapEvent() {
        val h = harness()
        h.pipeline.start()
        try {
            h.pipeline.tapGap("callA", PcmTapDirection.FAR, droppedSamples = 1600, sampleRateHz = 16000)
            waitUntil { h.events.any { it.kind == EvenStevenEvent.Caption.KIND_GAP } }
            val gap = h.events.first { it.kind == EvenStevenEvent.Caption.KIND_GAP }
            assertEquals("far", gap.side)
            assertEquals("overflow", gap.reason)
            assertTrue((gap.droppedMs ?: 0L) > 0L)
        } finally {
            close(h)
        }
    }

    @Test
    fun deferredBackendBindsThroughDrainRetryAndAnnotatesEvents() {
        val h = deferredHarness(notifyListener = false)
        h.pipeline.start()
        try {
            // Pending at start: the engine must not claim an engine yet.
            assertNull("pending backend must not be bound at start", h.pipeline.activeBackendId())
            h.backend.resolve()
            // The drain thread's rate-limited retryPending() binds it and the
            // pipeline helper publishes the id (the regression: engine=null).
            waitUntil { h.pipeline.activeBackendId() == TranscriptionBackendId.MOONSHINE }
            Thread.sleep(100) // let the drain iteration publish activeEngineId
            repeat(10) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            waitUntil {
                h.events.any {
                    it.kind == EvenStevenEvent.Caption.KIND_FINAL && it.engine == "MOONSHINE"
                }
            }
            val final = h.events.first {
                it.kind == EvenStevenEvent.Caption.KIND_FINAL && it.engine == "MOONSHINE"
            }
            assertEquals("MOONSHINE", final.engine)
            assertNotNull(final.engine)
        } finally {
            close(h)
        }
    }

    @Test
    fun deferredBackendBindsThroughAvailabilityCallbackAndAnnotatesEvents() {
        val h = deferredHarness(notifyListener = true)
        h.pipeline.start()
        try {
            assertNull("pending backend must not be bound at start", h.pipeline.activeBackendId())
            h.backend.resolve()
            waitUntil { h.pipeline.activeBackendId() == TranscriptionBackendId.MOONSHINE }
            Thread.sleep(100) // helper publishes activeEngineId in the same iteration
            repeat(10) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            waitUntil {
                h.events.any {
                    it.kind == EvenStevenEvent.Caption.KIND_FINAL && it.engine == "MOONSHINE"
                }
            }
            val final = h.events.first {
                it.kind == EvenStevenEvent.Caption.KIND_FINAL && it.engine == "MOONSHINE"
            }
            assertEquals("MOONSHINE", final.engine)
            // Keep feeding after the callback bind: the engine id must stick.
            repeat(5) { feedTone(h.pipeline, PcmTapDirection.NEAR, 800) }
            waitUntil {
                h.events.count {
                    it.kind == EvenStevenEvent.Caption.KIND_FINAL && it.engine == "MOONSHINE"
                } >= 2
            }
        } finally {
            close(h)
        }
    }

    @Test
    fun deferredBindUnlocksSpeechNoTextAlarm() {
        val h = deferredHarness(notifyListener = false, emitText = false)
        h.pipeline.start()
        try {
            assertNull("pending backend must not be bound at start", h.pipeline.activeBackendId())
            h.backend.resolve()
            waitUntil { h.pipeline.activeBackendId() == TranscriptionBackendId.MOONSHINE }
            Thread.sleep(100) // helper publishes activeEngineId in the same iteration
            // Sustained loud audio with no text: the health alarm must be
            // emitted (with the bound engine) instead of being suppressed by
            // the old null activeEngineId.
            var fed = 0
            while (fed < 60) {
                feedTone(h.pipeline, PcmTapDirection.NEAR, 800)
                fed++
                waitUntil { h.pipeline.telemetry(PcmTapDirection.NEAR).consumedSamples >= fed * 800L }
            }
            waitUntil(15_000) { h.events.any { it.kind == EvenStevenEvent.Caption.KIND_SPEECH_NO_TEXT } }
            val alarm = h.events.first { it.kind == EvenStevenEvent.Caption.KIND_SPEECH_NO_TEXT }
            assertEquals("MOONSHINE", alarm.engine)
            assertNotNull(alarm.rmsDbfs)
        } finally {
            close(h)
        }
    }
}

/** Alias keeps the harness readable without importing the nested type everywhere. */
private typealias StevenCaptionEvent = EvenStevenEvent.Caption
