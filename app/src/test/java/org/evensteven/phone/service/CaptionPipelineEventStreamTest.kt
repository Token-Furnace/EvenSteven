package org.evensteven.phone.service

import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.remotecontrol.EvenStevenEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
}

/** Alias keeps the harness readable without importing the nested type everywhere. */
private typealias StevenCaptionEvent = EvenStevenEvent.Caption
