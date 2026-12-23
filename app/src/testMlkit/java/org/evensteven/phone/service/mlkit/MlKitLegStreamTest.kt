package org.evensteven.phone.service.mlkit

import org.evensteven.phone.sip.GapEvent
import org.evensteven.phone.sip.GapReason
import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

/** #834: the pull-mode leg stream state machine, with fake pipes and sessions. */
class MlKitLegStreamTest {

    private fun gap(): GapEvent = GapEvent(
        callKey = "call",
        direction = PcmTapDirection.NEAR,
        reason = GapReason.OVERFLOW,
        firstSeq = 10,
        lastSeq = 20,
        droppedSamples = 10,
        droppedMs = 20,
        sampleRateHz = 16_000,
        wallTimeMs = 0,
        fillRatioAtEvent = 0.5f,
    )

    private fun stream(
        pipeFactory: LegPipeFactory = FakeLegPipeFactory(),
        sessionFactory: RecognitionSessionFactory = FakeRecognitionSessionFactory(),
        sink: RecordingCaptionSink = RecordingCaptionSink(),
        listener: RecordingTranscriptionListener = RecordingTranscriptionListener(),
        backoff: MlKitBackoffPolicy = MlKitBackoffPolicy(maxRetries = 2, baseDelayMs = 1, maxDelayMs = 2),
        queueChunks: Int = MlKitLegStream.DEFAULT_QUEUE_CHUNKS,
    ): StreamHarness {
        val emitter = MlKitCaptionEmitter(
            sink = sink,
            listener = listener,
            backendId = org.evensteven.phone.sip.TranscriptionBackendId.MLKIT_BASIC,
            direction = PcmTapDirection.NEAR,
            generation = { 9L },
            nowMs = { System.nanoTime() / 1_000_000 },
        )
        val stream = MlKitLegStream(
            direction = PcmTapDirection.NEAR,
            mode = MlKitMode.BASIC,
            emitter = emitter,
            pipeFactory = pipeFactory,
            sessionFactory = sessionFactory,
            backoff = backoff,
            queueCapacityChunks = queueChunks,
            flushTimeoutMs = 500,
        )
        return StreamHarness(stream, pipeFactory, sessionFactory, sink, listener)
    }

    private data class StreamHarness(
        val stream: MlKitLegStream,
        val pipes: LegPipeFactory,
        val sessions: RecognitionSessionFactory,
        val sink: RecordingCaptionSink,
        val listener: RecordingTranscriptionListener,
    )

    @Test
    fun writesPcm16LittleEndianIntoPipe() {
        val pipeFactory = FakeLegPipeFactory()
        val harness = stream(pipeFactory = pipeFactory)
        try {
            val samples = shortArrayOf(0x0102, (-2).toShort())
            assertEquals(2, harness.stream.write(samples, 0, 2))
            waitUntil { pipeFactory.pipes.isNotEmpty() && pipeFactory.pipes[0].buffer.size() == 4 }
            val bytes = pipeFactory.pipes[0].buffer.toByteArray()
            assertEquals(listOf<Byte>(0x02, 0x01, 0xFE.toByte(), 0xFF.toByte()), bytes.toList())
        } finally {
            harness.stream.closeForCallEnd()
        }
        assertTrue(harness.stream.awaitTerminated(2_000))
    }

    @Test
    fun partialsAndFinalsMapToKeyedSink() {
        val sessionFactory = FakeRecognitionSessionFactory()
        val harness = stream(sessionFactory = sessionFactory)
        try {
            harness.stream.write(ShortArray(320) { 1 }, 0, 320)
            waitUntil { sessionFactory.sessions.isNotEmpty() }
            val session = sessionFactory.sessions[0]
            session.emit(RecognitionEvent.Partial("hello"))
            session.emit(RecognitionEvent.Partial("hello world"))
            session.emit(RecognitionEvent.Final("hello world"))
            session.emit(RecognitionEvent.Partial("next"))
            val events = harness.sink.events
            waitUntil { events.size >= 4 }
            val partials = harness.sink.of(RecordingCaptionSink.Kind.PARTIAL)
            val finals = harness.sink.of(RecordingCaptionSink.Kind.FINAL)
            assertEquals(0L, partials[0].key.engineUtteranceId)
            assertEquals(0, partials[0].key.revision)
            assertEquals("hello", partials[0].text)
            assertEquals(1, partials[1].key.revision)
            assertEquals(0L, finals[0].key.engineUtteranceId)
            assertEquals("hello world", finals[0].text)
            // A final is terminal: the next partial starts a new utterance.
            assertEquals(1L, partials[2].key.engineUtteranceId)
            assertEquals(9L, partials[2].key.callGeneration)
            assertEquals(PcmTapDirection.NEAR, partials[2].key.direction)
        } finally {
            harness.stream.closeForCallEnd()
        }
    }

    @Test
    fun closeForCallEndIsIdempotentAndClosesEachResourceOnce() {
        val pipeFactory = FakeLegPipeFactory()
        val sessionFactory = FakeRecognitionSessionFactory()
        val harness = stream(pipeFactory = pipeFactory, sessionFactory = sessionFactory)
        harness.stream.write(ShortArray(160) { 1 }, 0, 160)
        waitUntil { sessionFactory.sessions.isNotEmpty() && pipeFactory.pipes.isNotEmpty() }
        harness.stream.closeForCallEnd()
        harness.stream.closeForCallEnd()
        assertTrue(harness.stream.awaitTerminated(2_000))
        assertEquals(1, sessionFactory.sessions[0].closeCount.get())
        assertEquals(1, (pipeFactory.pipes[0].writeEnd as FakeWriteEnd).closeCount())
    }

    @Test
    fun closeForGapThenCallEndClosesOnce() {
        val pipeFactory = FakeLegPipeFactory()
        val sessionFactory = FakeRecognitionSessionFactory()
        val harness = stream(pipeFactory = pipeFactory, sessionFactory = sessionFactory)
        harness.stream.write(ShortArray(160) { 1 }, 0, 160)
        waitUntil { sessionFactory.sessions.isNotEmpty() && pipeFactory.pipes.isNotEmpty() }
        harness.stream.closeForGap(gap())
        harness.stream.closeForCallEnd()
        assertTrue(harness.stream.awaitTerminated(2_000))
        assertEquals(1, sessionFactory.sessions[0].closeCount.get())
        assertEquals(1, (pipeFactory.pipes[0].writeEnd as FakeWriteEnd).closeCount())
    }

    @Test
    fun busyErrorRetriesAreBoundedThenReportUnavailable() {
        val sessionFactory = FakeRecognitionSessionFactory().apply {
            onSession = { session ->
                session.emit(
                    RecognitionEvent.Error(
                        category = "BUSY",
                        errorCode = 3,
                        message = "busy",
                        retryDelayMs = 0,
                        retryable = true,
                    ),
                )
            }
        }
        val harness = stream(
            sessionFactory = sessionFactory,
            backoff = MlKitBackoffPolicy(maxRetries = 2, baseDelayMs = 1, maxDelayMs = 2),
        )
        try {
            val chunk = ShortArray(320) { 1 }
            val deadline = System.currentTimeMillis() + 5_000
            while (harness.listener.unavailable.isEmpty() && System.currentTimeMillis() < deadline) {
                harness.stream.write(chunk, 0, chunk.size)
                Thread.sleep(2)
            }
            assertTrue("terminal unavailability not reported", harness.listener.unavailable.isNotEmpty())
            assertTrue(harness.stream.isTerminal())
            // initial attempt + maxRetries retries, never more
            assertEquals(3, sessionFactory.sessions.size)
            val reason = (harness.listener.unavailable[0] as
                org.evensteven.phone.sip.UnavailableReason.Backend).reason
            assertTrue(reason, reason.contains("BUSY"))
        } finally {
            harness.stream.closeForCallEnd()
        }
    }

    @Test
    fun busyErrorDuringTheCallWaitsForTheRequestedDelay() {
        val sessionFactory = FakeRecognitionSessionFactory()
        val harness = stream(
            sessionFactory = sessionFactory,
            backoff = MlKitBackoffPolicy(maxRetries = 2, baseDelayMs = 1, maxDelayMs = 600),
        )
        val chunk = ShortArray(320) { 1 }
        fun writeUntilSessions(count: Int) {
            val deadline = System.currentTimeMillis() + 5_000
            while (sessionFactory.sessions.size < count && System.currentTimeMillis() < deadline) {
                harness.stream.write(chunk, 0, chunk.size)
                Thread.sleep(5)
            }
            assertEquals(count, sessionFactory.sessions.size)
        }
        try {
            writeUntilSessions(1)
            val busyAt = System.nanoTime()
            sessionFactory.sessions[0].emit(
                RecognitionEvent.Error(
                    category = "BUSY",
                    errorCode = 3,
                    message = "busy",
                    retryDelayMs = 600,
                    retryable = true,
                ),
            )
            writeUntilSessions(2)
            val waitedMs = (System.nanoTime() - busyAt) / 1_000_000
            assertTrue("retried after $waitedMs ms", waitedMs >= 550)
        } finally {
            harness.stream.closeForCallEnd()
        }
    }

    @Test
    fun queueOverflowMarksOneGap() {
        val gate = CountDownLatch(1)
        val pipeFactory = FakeLegPipeFactory(gate = gate)
        val harness = stream(pipeFactory = pipeFactory, queueChunks = 1)
        try {
            val chunk = ShortArray(320) { 1 }
            for (i in 0 until 6) harness.stream.write(chunk, 0, chunk.size)
            waitUntil { harness.sink.of(RecordingCaptionSink.Kind.GAP).isNotEmpty() }
            val gaps = harness.sink.of(RecordingCaptionSink.Kind.GAP)
            assertEquals(1, gaps.size)
            assertEquals("mlkit-queue-overflow", gaps[0].text)
        } finally {
            gate.countDown()
            harness.stream.closeForCallEnd()
        }
    }

    @Test
    fun terminalErrorStopsTheStreamAndKeepsResourcesClosed() {
        val sessionFactory = FakeRecognitionSessionFactory().apply {
            onSession = { session ->
                session.emit(
                    RecognitionEvent.Error(
                        category = "BACKGROUND_USE_BLOCKED",
                        errorCode = 15,
                        message = "app is in background",
                        retryable = false,
                    ),
                )
            }
        }
        val harness = stream(sessionFactory = sessionFactory)
        try {
            harness.stream.write(ShortArray(320) { 1 }, 0, 320)
            waitUntil { harness.listener.unavailable.isNotEmpty() }
            val reason = (harness.listener.unavailable[0] as
                org.evensteven.phone.sip.UnavailableReason.Backend).reason
            assertTrue(reason, reason.contains("BACKGROUND_USE_BLOCKED"))
            // Further audio is not fed to a dead session.
            harness.stream.write(ShortArray(320) { 1 }, 0, 320)
        } finally {
            harness.stream.closeForCallEnd()
        }
        assertTrue(harness.stream.awaitTerminated(2_000))
        assertFalse(sessionFactory.sessions[0].closed.get().not())
    }
}
