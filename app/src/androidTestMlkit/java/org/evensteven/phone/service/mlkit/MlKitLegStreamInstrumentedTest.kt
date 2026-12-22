package org.evensteven.phone.service.mlkit

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.evensteven.phone.sip.GapEvent
import org.evensteven.phone.sip.GapReason
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.TranscriptionBackendId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #834: pull-stream lifecycle on REAL ParcelFileDescriptor pipes (no Speech
 * Services needed). Proves the DESIGN-D 4.4 leak/close contract with a fake
 * recognizer: fd count returns to baseline after repeated start/stop, two
 * sessions run independently, and close is exactly once.
 */
@RunWith(AndroidJUnit4::class)
class MlKitLegStreamInstrumentedTest {

    private class FakePfdSession(
        private val readEnd: LegPipeReadEnd,
        private val onEvent: (RecognitionEvent) -> Unit,
        private val onFlowEnded: () -> Unit,
    ) : RecognitionSession {
        val closed = AtomicBoolean(false)
        val closeCount = java.util.concurrent.atomic.AtomicInteger(0)

        override fun stop() = Unit

        override fun close() {
            closeCount.incrementAndGet()
            if (closed.compareAndSet(false, true)) {
                (readEnd as PfdReadEnd).pfd.close()
                onFlowEnded()
            }
        }

        fun emit(event: RecognitionEvent) = onEvent(event)
    }

    private class FakePfdSessionFactory : RecognitionSessionFactory {
        val sessions = CopyOnWriteArrayList<FakePfdSession>()
        override fun start(
            readEnd: LegPipeReadEnd,
            onEvent: (RecognitionEvent) -> Unit,
            onFlowEnded: () -> Unit,
        ): RecognitionSession =
            FakePfdSession(readEnd, onEvent, onFlowEnded).also { sessions += it }
    }

    private class SilentSink : org.evensteven.phone.sip.CaptionSink {
        override fun onPartial(key: org.evensteven.phone.sip.CaptionKey, text: String) = Unit
        override fun onFinal(key: org.evensteven.phone.sip.CaptionKey, text: String) = Unit
        override fun onGap(key: org.evensteven.phone.sip.CaptionKey, category: String) = Unit
    }

    private class RecordingListener : org.evensteven.phone.sip.TranscriptionListener {
        val unavailable = CopyOnWriteArrayList<org.evensteven.phone.sip.UnavailableReason>()
        override fun onPartial(
            backend: TranscriptionBackendId,
            direction: PcmTapDirection,
            text: String,
        ) = Unit
        override fun onFinal(
            backend: TranscriptionBackendId,
            direction: PcmTapDirection,
            text: String,
        ) = Unit
        override fun onUnavailable(reason: org.evensteven.phone.sip.UnavailableReason) {
            unavailable += reason
        }
    }

    private fun newStream(
        sessionFactory: RecognitionSessionFactory,
        direction: PcmTapDirection = PcmTapDirection.NEAR,
    ): MlKitLegStream {
        val emitter = MlKitCaptionEmitter(
            sink = SilentSink(),
            listener = RecordingListener(),
            backendId = TranscriptionBackendId.MLKIT_BASIC,
            direction = direction,
            generation = { 1L },
            nowMs = { System.nanoTime() / 1_000_000 },
        )
        return MlKitLegStream(
            direction = direction,
            mode = MlKitMode.BASIC,
            emitter = emitter,
            pipeFactory = PfdLegPipeFactory,
            sessionFactory = sessionFactory,
            flushTimeoutMs = 1_000,
        )
    }

    private fun fdCount(): Int = File("/proc/self/fd").list()?.size ?: -1

    @Test
    fun tenStartStopCyclesReturnToFdBaseline() {
        val sessionFactory = FakePfdSessionFactory()
        val baseline = fdCount()
        repeat(10) {
            val stream = newStream(sessionFactory)
            stream.write(ShortArray(1_600) { (it % 100).toShort() }, 0, 1_600)
            stream.closeForCallEnd()
            assertTrue(stream.awaitTerminated(2_000))
        }
        val finalCount = fdCount()
        // Small tolerance for the test harness's own transient fds; a real
        // leak would be +2 fds per cycle (read+write end).
        assertTrue("fd count grew $baseline -> $finalCount", finalCount <= baseline + 4)
        assertEquals(10, sessionFactory.sessions.size)
        sessionFactory.sessions.forEach { assertEquals(1, it.closeCount.get()) }
    }

    @Test
    fun twoLegsRunIndependently() {
        val sessionFactory = FakePfdSessionFactory()
        val near = newStream(sessionFactory, PcmTapDirection.NEAR)
        val far = newStream(sessionFactory, PcmTapDirection.FAR)
        near.write(ShortArray(1_600) { 1 }, 0, 1_600)
        far.write(ShortArray(1_600) { 2 }, 0, 1_600)
        near.closeForCallEnd()
        far.closeForCallEnd()
        assertTrue(near.awaitTerminated(2_000))
        assertTrue(far.awaitTerminated(2_000))
        assertEquals(2, sessionFactory.sessions.size)
    }

    @Test
    fun closeForCallEndTwiceAndAfterGapClosesOnce() {
        val sessionFactory = FakePfdSessionFactory()
        val stream = newStream(sessionFactory)
        stream.write(ShortArray(320) { 1 }, 0, 320)
        stream.closeForGap(
            GapEvent(
                callKey = "call",
                direction = PcmTapDirection.NEAR,
                reason = GapReason.OVERFLOW,
                firstSeq = 0,
                lastSeq = 10,
                droppedSamples = 10,
                droppedMs = 20,
                sampleRateHz = 16_000,
                wallTimeMs = 0,
                fillRatioAtEvent = 0.5f,
            ),
        )
        stream.closeForCallEnd()
        stream.closeForCallEnd()
        assertTrue(stream.awaitTerminated(2_000))
        assertEquals(1, sessionFactory.sessions[0].closeCount.get())
    }
}
