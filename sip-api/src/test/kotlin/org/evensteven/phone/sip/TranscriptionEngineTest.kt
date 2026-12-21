package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NPU-transcript spike: fallback chain contract with fake transcribers.
 * Selection order LITERT -> ORT_QNN -> WHISPER_CPP is enforced regardless of
 * list order; skipped backends surface typed reasons; all-unavailable stays
 * inert; start/stop idempotent; pre-start frames dropped silently; engine
 * never throws even when backends or the listener misbehave.
 */
class TranscriptionEngineTest {

    private fun engine(
        backends: List<Transcriber>,
        listener: RecordingListener = RecordingListener(),
        requested: TranscriptionBackendId? = null,
    ): TranscriptionEngine = TranscriptionEngine(backends, listener, requested)

    private var seq = 0L
    private fun chunk(direction: PcmTapDirection, samples: ShortArray): PcmChunk =
        PcmChunk(
            callKey = "call",
            direction = direction,
            generation = 1L,
            startSeq = seq.also { seq += samples.size },
            samples = samples,
            capturedAtMs = 0L,
        )

    private class FakeTranscriber(
        override val id: TranscriptionBackendId,
        private val available: Boolean = false,
        private val reason: String? = null,
        private val startThrows: Boolean = false,
        private val pushThrows: Boolean = false,
    ) : Transcriber {
        var started = 0
        var stopped = 0
        var availabilityChecks = 0
        val pushed = mutableListOf<String>()

        override fun isAvailable(): BackendAvailability {
            availabilityChecks++
            return BackendAvailability(backend = id, available = available, reason = reason)
        }

        override fun start() {
            if (startThrows) throw IllegalStateException("fake start crash")
            started++
        }

        override fun stop() {
            stopped++
        }

        override fun pushPcm(chunk: PcmChunk) {
            if (pushThrows) throw IllegalStateException("fake push crash")
            pushed.add("dir=${chunk.direction} frames=${chunk.sampleCount} seq=${chunk.startSeq}")
        }
    }

    private class RecordingListener : TranscriptionListener {
        val unavailable = mutableListOf<UnavailableReason>()
        var partials = 0
        var finals = 0
        var throwOnUnavailable: Boolean = false

        override fun onPartial(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) { partials++ }
        override fun onFinal(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) { finals++ }
        override fun onUnavailable(reason: UnavailableReason) {
            unavailable.add(reason)
            if (throwOnUnavailable) throw IllegalStateException("fake listener crash")
        }
    }

    @Test
    fun priorityOrderWinsRegardlessOfListOrder() {
        val whisper = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = true)
        val ort = FakeTranscriber(TranscriptionBackendId.ORT_QNN, available = true)
        val litert = FakeTranscriber(TranscriptionBackendId.LITERT, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(whisper, ort, litert), listener)

        engine.start()

        assertEquals(1, litert.started)
        assertEquals(0, ort.started)
        assertEquals(0, whisper.started)
        assertTrue("available chain must not report unavailability", listener.unavailable.isEmpty())
    }

    @Test
    fun fallbackSkipsUnavailableBackendsWithTypedReasons() {
        val litert = FakeTranscriber(TranscriptionBackendId.LITERT, available = false, reason = "litert missing")
        val ort = FakeTranscriber(TranscriptionBackendId.ORT_QNN, available = false, reason = "ort missing")
        val whisper = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(litert, ort, whisper), listener)

        engine.start()

        assertEquals(0, litert.started)
        assertEquals(0, ort.started)
        assertEquals(1, whisper.started)
        assertEquals(
            listOf(
                UnavailableReason.Backend(TranscriptionBackendId.LITERT, "litert missing"),
                UnavailableReason.Backend(TranscriptionBackendId.ORT_QNN, "ort missing"),
            ),
            listener.unavailable
        )
        assertFalse(listener.unavailable.contains(UnavailableReason.AllBackends))
    }

    @Test
    fun midChainWinnerStopsEvaluatingLowerPriorityBackends() {
        val litert = FakeTranscriber(TranscriptionBackendId.LITERT, available = false, reason = "no litert")
        val ort = FakeTranscriber(TranscriptionBackendId.ORT_QNN, available = true)
        val whisper = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(litert, ort, whisper), listener)

        engine.start()

        assertEquals(1, ort.started)
        assertEquals(0, whisper.started)
        assertEquals(0, whisper.availabilityChecks)
        assertEquals(listOf(UnavailableReason.Backend(TranscriptionBackendId.LITERT, "no litert")), listener.unavailable)
    }

    @Test
    fun allUnavailableReportsEveryBackendThenAllBackendsAndStaysInert() {
        val litert = FakeTranscriber(TranscriptionBackendId.LITERT, available = false, reason = "r1")
        val ort = FakeTranscriber(TranscriptionBackendId.ORT_QNN, available = false, reason = "r2")
        val whisper = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = false, reason = "r3")
        val listener = RecordingListener()
        val engine = engine(listOf(litert, ort, whisper), listener)

        engine.start()

        assertEquals(0, litert.started)
        assertEquals(0, ort.started)
        assertEquals(0, whisper.started)
        assertEquals(
            listOf(
                UnavailableReason.Backend(TranscriptionBackendId.LITERT, "r1"),
                UnavailableReason.Backend(TranscriptionBackendId.ORT_QNN, "r2"),
                UnavailableReason.Backend(TranscriptionBackendId.WHISPER_CPP, "r3"),
                UnavailableReason.AllBackends,
            ),
            listener.unavailable
        )
        // stays inert: frames pushed afterwards are dropped silently, stop is a no-op
        engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(1, 2)))
        engine.stop()
        assertEquals(0, listener.partials)
        assertEquals(0, listener.finals)
    }

    @Test
    fun startAndStopAreIdempotent() {
        val backend = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = true)
        val engine = engine(listOf(backend), RecordingListener())

        engine.start()
        engine.start()
        assertEquals(1, backend.started)

        engine.stop()
        engine.stop()
        assertEquals(1, backend.stopped)

        // after stop the chain can start again
        engine.start()
        assertEquals(2, backend.started)
        engine.stop()
        assertEquals(2, backend.stopped)
    }

    @Test
    fun stopWithoutStartIsNoOp() {
        val backend = FakeTranscriber(TranscriptionBackendId.LITERT, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(backend), listener)

        engine.stop()
        assertEquals(0, backend.stopped)
        assertTrue(listener.unavailable.isEmpty())
    }

    @Test
    fun pushBeforeStartIsDroppedSilentlyAndCounted() {
        val backend = FakeTranscriber(TranscriptionBackendId.LITERT, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(backend), listener)

        engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(7)))
        engine.pushPcm(chunk(PcmTapDirection.FAR, shortArrayOf(8, 9)))

        assertEquals(0, backend.pushed.size)
        assertEquals(2, engine.droppedBeforeStartCount())
        assertEquals(0, listener.partials)
        assertEquals(0, listener.finals)

        engine.start()
        engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(7)))
        assertEquals(1, backend.pushed.size)
        assertTrue(backend.pushed.first().contains("dir=NEAR"))
    }

    @Test
    fun pushAfterAllUnavailableIsDroppedWithoutThrow() {
        val backend = FakeTranscriber(TranscriptionBackendId.LITERT, available = false, reason = "nope")
        val engine = engine(listOf(backend), RecordingListener())
        engine.start()
        engine.pushPcm(chunk(PcmTapDirection.FAR, shortArrayOf(1)))
        assertEquals(0, backend.pushed.size)
    }

    @Test
    fun crashingBackendCountsAsUnavailableAndChainContinues() {
        val litert = FakeTranscriber(TranscriptionBackendId.LITERT)
        val crashing = object : Transcriber {
            override val id: TranscriptionBackendId = TranscriptionBackendId.ORT_QNN
            override fun isAvailable(): BackendAvailability = throw IllegalStateException("probe crash")
            override fun start() {}
            override fun stop() {}
            override fun pushPcm(chunk: PcmChunk) {}
        }
        val whisper = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(litert, crashing, whisper), listener)

        engine.start() // must not throw

        assertEquals(1, whisper.started)
        assertEquals(2, listener.unavailable.size)
        val ortReport = listener.unavailable[1] as UnavailableReason.Backend
        assertEquals(TranscriptionBackendId.ORT_QNN, ortReport.backend)
        assertTrue(ortReport.reason.contains("crash"))
    }

    @Test
    fun startCrashSkipsBackendWithReason() {
        val litert = FakeTranscriber(TranscriptionBackendId.LITERT, available = true, startThrows = true)
        val whisper = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(litert, whisper), listener)

        engine.start() // must not throw

        assertEquals(0, litert.started)
        assertEquals(1, whisper.started)
        assertEquals(1, listener.unavailable.size)
        val report = listener.unavailable.first() as UnavailableReason.Backend
        assertEquals(TranscriptionBackendId.LITERT, report.backend)
        assertTrue(report.reason.contains("start crashed"))
    }

    @Test
    fun crashingListenerNeverBreaksEngine() {
        val backend = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = false, reason = "down")
        val listener = RecordingListener().apply { throwOnUnavailable = true }
        val engine = engine(listOf(backend), listener)

        engine.start() // listener throws per report; engine must survive and still emit AllBackends
        assertTrue(listener.unavailable.contains(UnavailableReason.AllBackends))
    }

    @Test
    fun pushCrashInsideActiveBackendIsContained() {
        val backend = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = true, pushThrows = true)
        val engine = engine(listOf(backend), RecordingListener())
        engine.start()
        engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(1))) // must not throw
        assertEquals(1, backend.started)
    }

    @Test
    fun unavailableWithoutReasonIsRecordedLoudlyNotSilently() {
        val silent = FakeTranscriber(TranscriptionBackendId.LITERT, available = false, reason = null)
        val whisper = FakeTranscriber(TranscriptionBackendId.WHISPER_CPP, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(silent, whisper), listener)

        engine.start()

        assertEquals(1, whisper.started)
        val report = listener.unavailable.first() as UnavailableReason.Backend
        assertEquals(TranscriptionBackendId.LITERT, report.backend)
        assertTrue(report.reason.contains("contract-violation"))
    }

    @Test
    fun explicitRequestedBackendWinsOverFallbackOrder() {
        val litert = FakeTranscriber(TranscriptionBackendId.LITERT, available = true)
        val moonshine = FakeTranscriber(TranscriptionBackendId.MOONSHINE, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(litert, moonshine), listener, requested = TranscriptionBackendId.MOONSHINE)

        engine.start()

        assertEquals(0, litert.started)
        assertEquals(1, moonshine.started)
        assertTrue(listener.unavailable.isEmpty())
    }

    @Test
    fun explicitRequestedBackendUnavailableIsReportedNeverReplaced() {
        val litert = FakeTranscriber(TranscriptionBackendId.LITERT, available = true)
        val mlkit = FakeTranscriber(
            TranscriptionBackendId.MLKIT_ADVANCED,
            available = false,
            reason = "checkStatus=DOWNLOADABLE",
        )
        val listener = RecordingListener()
        val engine = engine(listOf(litert, mlkit), listener, requested = TranscriptionBackendId.MLKIT_ADVANCED)

        engine.start()

        assertEquals(0, litert.started)
        assertEquals(0, mlkit.started)
        assertEquals(
            listOf(
                UnavailableReason.Backend(TranscriptionBackendId.MLKIT_ADVANCED, "checkStatus=DOWNLOADABLE"),
                UnavailableReason.AllBackends,
            ),
            listener.unavailable
        )
    }

    @Test
    fun requestedBackendNotInListIsReportedAllBackends() {
        val litert = FakeTranscriber(TranscriptionBackendId.LITERT, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(litert), listener, requested = TranscriptionBackendId.MOONSHINE)

        engine.start()

        assertEquals(0, litert.started)
        assertEquals(listOf<UnavailableReason>(UnavailableReason.AllBackends), listener.unavailable)
    }

    @Test
    fun prepareAsksEveryCandidateAndContainsCrashes() {
        val prepared = mutableListOf<TranscriptionBackendId>()
        val ok = object : Transcriber {
            override val id = TranscriptionBackendId.MOONSHINE
            override fun isAvailable() = BackendAvailability(id, true, null)
            override fun prepare(): BackendAvailability {
                prepared.add(id)
                return BackendAvailability(id, true, null)
            }
            override fun start() {}
            override fun stop() {}
            override fun pushPcm(chunk: PcmChunk) {}
        }
        val crashing = object : Transcriber {
            override val id = TranscriptionBackendId.MLKIT_BASIC
            override fun isAvailable() = BackendAvailability(id, true, null)
            override fun prepare(): BackendAvailability = throw IllegalStateException("boom")
            override fun start() {}
            override fun stop() {}
            override fun pushPcm(chunk: PcmChunk) {}
        }
        val verdicts = engine(listOf(ok, crashing)).prepare()
        assertEquals(listOf(TranscriptionBackendId.MOONSHINE), prepared)
        assertEquals(2, verdicts.size)
        assertTrue(verdicts[0].available)
        assertFalse(verdicts[1].available)
        assertEquals(
            "prepare crashed category=IllegalStateException",
            verdicts[1].reason
        )
    }

    @Test
    fun stopReleasesPreparedButNeverStartedBackends() {
        var stopped = 0
        val backend = object : Transcriber {
            override val id = TranscriptionBackendId.MOONSHINE
            override fun isAvailable() = BackendAvailability(id, true, null)
            override fun prepare() = BackendAvailability(id, true, null)
            override fun start() {}
            override fun stop() {
                stopped++
            }
            override fun pushPcm(chunk: PcmChunk) {}
        }
        val engine = engine(listOf(backend))
        engine.prepare()
        engine.stop()
        assertEquals("prepared resources must be released at call end", 1, stopped)
        engine.stop()
        assertEquals("idempotent", 1, stopped)
    }
}
