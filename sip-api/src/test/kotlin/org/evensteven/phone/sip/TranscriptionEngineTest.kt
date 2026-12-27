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
        var available: Boolean = false,
        private var reason: String? = null,
        private val startThrows: Boolean = false,
        private val pushThrows: Boolean = false,
        var pending: Boolean = false,
    ) : Transcriber {
        var started = 0
        var stopped = 0
        var availabilityChecks = 0
        val pushed = mutableListOf<String>()
        val decoding = mutableListOf<String>()
        var onStart: () -> Unit = {}
        val pushedAtDelivery = mutableListOf<Int>()

        override fun startupAudioDelivered() {
            pushedAtDelivery.add(pushed.size)
        }

        override fun setDecoding(direction: PcmTapDirection, on: Boolean) {
            decoding.add("$direction=$on")
        }

        var peekVerdict: BackendAvailability? = null

        override fun isAvailable(): BackendAvailability {
            availabilityChecks++
            return BackendAvailability(backend = id, available = available, reason = reason, pending = pending)
        }

        override fun peekAvailability(): BackendAvailability? = peekVerdict

        override val availabilityPeekSupported: Boolean get() = peekVerdict != null

        override fun start() {
            if (startThrows) throw IllegalStateException("fake start crash")
            started++
            onStart()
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
        val gaps = mutableListOf<String>()
        var partials = 0
        var finals = 0
        var throwOnUnavailable: Boolean = false

        override fun onPartial(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) { partials++ }
        override fun onFinal(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) { finals++ }
        override fun onUnavailable(reason: UnavailableReason) {
            unavailable.add(reason)
            if (throwOnUnavailable) throw IllegalStateException("fake listener crash")
        }

        override fun onGap(backend: TranscriptionBackendId, direction: PcmTapDirection, category: String) {
            gaps.add("$backend/$direction/$category")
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
    fun pushBeforeStartIsRetainedAndDeliveredInOrderOnStart() {
        val backend = FakeTranscriber(TranscriptionBackendId.LITERT, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(backend), listener)

        engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(7)))
        engine.pushPcm(chunk(PcmTapDirection.FAR, shortArrayOf(8, 9)))

        assertEquals(0, backend.pushed.size)
        assertEquals("both chunks retained for the coming backend", 2, engine.retainedBeforeStartCount())
        assertEquals(0L, engine.droppedBeforeStartCount())
        assertEquals(0, listener.partials)
        assertEquals(0, listener.finals)

        engine.start()
        assertEquals(2, backend.pushed.size)
        assertTrue(backend.pushed[0].contains("dir=NEAR"))
        assertTrue(backend.pushed[1].contains("dir=FAR"))
        assertEquals(0, engine.retainedBeforeStartCount())
        assertEquals("told once, after all kept audio", listOf(2), backend.pushedAtDelivery)
    }

    @Test
    fun preStartAllowanceIsBoundedAndOverflowIsSurfacedAsGap() {
        val backend = FakeTranscriber(TranscriptionBackendId.LITERT, available = true)
        val listener = RecordingListener()
        val engine = TranscriptionEngine(listOf(backend), listener, preStartCapacitySamples = 10)
        // 5 chunks x 3 samples = 15 samples offered, allowance 10: 5 evicted.
        repeat(5) { engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(1, 2, 3))) }
        assertEquals(0, backend.pushed.size)
        engine.start()
        assertEquals(
            "evicted pre-start audio is a visible gap, never silent",
            listOf("LITERT/NEAR/startup_overflow"),
            listener.gaps,
        )
        val pushedSamples = backend.pushed.sumOf { it.substringAfter("frames=").substringBefore(' ').toInt() }
        assertEquals("retained audio still delivered", 9, pushedSamples)
    }

    @Test
    fun aSideThatIsOffIsNeitherKeptNorForwardedNorLost() {
        val backend = FakeTranscriber(TranscriptionBackendId.MOONSHINE, available = true)
        val listener = RecordingListener()
        val engine = TranscriptionEngine(listOf(backend), listener, preStartCapacitySamples = 4)
        repeat(3) { engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(1, 2))) } // one is evicted
        engine.setDecoding(PcmTapDirection.NEAR, false)
        repeat(2) { engine.pushPcm(chunk(PcmTapDirection.FAR, shortArrayOf(1, 2))) }
        engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(3)))
        engine.start()
        assertEquals("told before it starts", listOf("NEAR=false", "FAR=true"), backend.decoding)
        assertEquals("the whole allowance is free for the other side", 2, backend.pushed.size)
        assertTrue(backend.pushed.all { it.contains("dir=FAR") })
        assertEquals(emptyList<String>(), listener.gaps)

        engine.setDecoding(PcmTapDirection.NEAR, true)
        engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(4)))
        assertEquals("NEAR=true", backend.decoding.last())
        assertTrue(backend.pushed.last().contains("dir=NEAR"))
    }

    @Test
    fun aSwitchWhileTheBackendStartsReachesIt() {
        val backend = FakeTranscriber(TranscriptionBackendId.MOONSHINE, available = true)
        val engine = TranscriptionEngine(listOf(backend), RecordingListener())
        backend.onStart = { engine.setDecoding(PcmTapDirection.NEAR, false) }
        engine.start()
        assertEquals("NEAR=false", backend.decoding.last())
    }

    @Test
    fun pendingBackendIsNeverBound() {
        val advanced = FakeTranscriber(
            TranscriptionBackendId.MLKIT_ADVANCED,
            available = false,
            reason = "checkStatus pending",
            pending = true,
        )
        advanced.peekVerdict = BackendAvailability(
            TranscriptionBackendId.MLKIT_ADVANCED, false, "checkStatus pending", pending = true
        )
        val moonshine = FakeTranscriber(TranscriptionBackendId.MOONSHINE, available = true)
        val listener = RecordingListener()
        val engine = engine(listOf(advanced, moonshine), listener)

        engine.start()

        assertEquals("a pending backend must never be bound", 0, advanced.started)
        assertEquals(1, moonshine.started)
        assertFalse(listener.unavailable.contains(UnavailableReason.AllBackends))
    }

    @Test
    fun pendingThenAvailableBindsOnRetryAndFlushesBufferedAudioInOrder() {
        val advanced = FakeTranscriber(
            TranscriptionBackendId.MLKIT_ADVANCED,
            available = false,
            reason = "checkStatus pending",
            pending = true,
        )
        advanced.peekVerdict = BackendAvailability(
            TranscriptionBackendId.MLKIT_ADVANCED, false, "checkStatus pending", pending = true
        )
        val listener = RecordingListener()
        val engine = engine(listOf(advanced), listener)

        engine.start()
        assertEquals(0, advanced.started)
        engine.pushPcm(chunk(PcmTapDirection.NEAR, shortArrayOf(1)))
        engine.pushPcm(chunk(PcmTapDirection.FAR, shortArrayOf(2)))

        // The async probe answers AVAILABLE.
        advanced.available = true
        advanced.pending = false
        advanced.peekVerdict = BackendAvailability(TranscriptionBackendId.MLKIT_ADVANCED, true, null)
        engine.onBackendAvailabilityChanged(TranscriptionBackendId.MLKIT_ADVANCED)

        assertEquals(1, advanced.started)
        assertEquals(2, advanced.pushed.size)
        assertTrue(advanced.pushed[0].contains("dir=NEAR"))
        assertTrue(advanced.pushed[1].contains("dir=FAR"))
        assertFalse(listener.unavailable.contains(UnavailableReason.AllBackends))
    }

    @Test
    fun pendingThenUnavailableReportsAllBackends() {
        val advanced = FakeTranscriber(
            TranscriptionBackendId.MLKIT_ADVANCED,
            available = false,
            reason = "checkStatus pending",
            pending = true,
        )
        advanced.peekVerdict = BackendAvailability(
            TranscriptionBackendId.MLKIT_ADVANCED, false, "checkStatus pending", pending = true
        )
        val listener = RecordingListener()
        val engine = engine(listOf(advanced), listener)

        engine.start()
        advanced.pending = false
        advanced.peekVerdict = BackendAvailability(
            TranscriptionBackendId.MLKIT_ADVANCED, false, "checkStatus=UNAVAILABLE"
        )
        engine.onBackendAvailabilityChanged(TranscriptionBackendId.MLKIT_ADVANCED)

        assertEquals(0, advanced.started)
        assertTrue(listener.unavailable.contains(UnavailableReason.AllBackends))
    }

    @Test
    fun boundBackendLaterUnavailableFallsBackToNextInAuto() {
        val advanced = FakeTranscriber(TranscriptionBackendId.MLKIT_ADVANCED, available = true)
        val moonshine = FakeTranscriber(TranscriptionBackendId.MOONSHINE, available = true)
        moonshine.peekVerdict = BackendAvailability(TranscriptionBackendId.MOONSHINE, true, null)
        val listener = RecordingListener()
        val engine = engine(listOf(advanced, moonshine), listener)

        engine.start()
        assertEquals(1, advanced.started)
        assertEquals(0, moonshine.started)

        engine.onBackendUnavailable(
            UnavailableReason.Backend(TranscriptionBackendId.MLKIT_ADVANCED, "checkStatus changed")
        )

        assertEquals("AUTO falls back after a late unavailability", 1, moonshine.started)
        assertEquals(TranscriptionBackendId.MOONSHINE, engine.activeBackend()?.id)
    }

    @Test
    fun manualUnavailableNeverSilentlySwitches() {
        val advanced = FakeTranscriber(
            TranscriptionBackendId.MLKIT_ADVANCED,
            available = false,
            reason = "checkStatus=UNAVAILABLE",
        )
        val moonshine = FakeTranscriber(TranscriptionBackendId.MOONSHINE, available = true)
        val listener = RecordingListener()
        val engine = engine(
            listOf(advanced, moonshine),
            listener,
            requested = TranscriptionBackendId.MLKIT_ADVANCED,
        )

        engine.start()

        assertEquals(0, advanced.started)
        assertEquals("a manual choice is never replaced", 0, moonshine.started)
        assertEquals(
            listOf(
                UnavailableReason.Backend(TranscriptionBackendId.MLKIT_ADVANCED, "checkStatus=UNAVAILABLE"),
                UnavailableReason.AllBackends,
            ),
            listener.unavailable,
        )
    }

    @Test
    fun autoOrderIsAdvancedThenBasicThenMoonshine() {
        val advanced = FakeTranscriber(TranscriptionBackendId.MLKIT_ADVANCED, available = false, reason = "no aicore")
        val basic = FakeTranscriber(TranscriptionBackendId.MLKIT_BASIC, available = false, reason = "downloadable")
        val moonshine = FakeTranscriber(TranscriptionBackendId.MOONSHINE, available = true)

        val engine1 = engine(listOf(moonshine, basic, advanced), RecordingListener())
        engine1.start()
        assertEquals("unavailable Advanced is skipped", 0, advanced.started)
        assertEquals("unavailable Basic is skipped", 0, basic.started)
        assertEquals("Moonshine is the last AUTO candidate", 1, moonshine.started)

        val advancedAvailable = FakeTranscriber(TranscriptionBackendId.MLKIT_ADVANCED, available = true)
        val basicAvailable = FakeTranscriber(TranscriptionBackendId.MLKIT_BASIC, available = true)
        val moonshineFresh = FakeTranscriber(TranscriptionBackendId.MOONSHINE, available = true)
        val engine2 = engine(listOf(moonshineFresh, basicAvailable, advancedAvailable), RecordingListener())
        engine2.start()
        assertEquals("Advanced wins when available", 1, advancedAvailable.started)
        assertEquals("Basic is not bound when Advanced is available", 0, basicAvailable.started)
        assertEquals(0, moonshineFresh.started)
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

    @Test
    fun aCallThatEndsDuringTheModelLoadStillReleasesTheModel() {
        var stopped = 0
        lateinit var engine: TranscriptionEngine
        val backend = object : Transcriber {
            override val id = TranscriptionBackendId.MOONSHINE
            override fun isAvailable() = BackendAvailability(id, true, null)
            override fun prepare(): BackendAvailability {
                engine.stop()
                return BackendAvailability(id, true, null)
            }
            override fun start() {}
            override fun stop() {
                stopped++
            }
            override fun pushPcm(chunk: PcmChunk) {}
        }
        engine = engine(listOf(backend))
        engine.prepare()
        assertEquals(1, stopped)
    }

    @Test
    fun stopDuringPrepareIsStoppedOnlyOnceOnRepeatedStop() {
        var stopped = 0
        lateinit var engine: TranscriptionEngine
        val backend = object : Transcriber {
            override val id = TranscriptionBackendId.MOONSHINE
            override fun isAvailable() = BackendAvailability(id, true, null)
            override fun prepare(): BackendAvailability {
                engine.stop() // call ended while load was in flight
                return BackendAvailability(id, true, null)
            }
            override fun start() {}
            override fun stop() { stopped++ }
            override fun pushPcm(chunk: PcmChunk) {}
        }
        engine = engine(listOf(backend))
        engine.prepare()
        engine.stop() // repeated stop must not stop the already-dead prepared candidate again
        assertEquals("prepare-after-stop must be released exactly once", 1, stopped)
    }

    @Test
    fun startAfterStopDuringPrepareDoesNotBindStoppedCandidate() {
        var stopped = 0
        var started = 0
        lateinit var engine: TranscriptionEngine
        val backend = object : Transcriber {
            override val id = TranscriptionBackendId.MOONSHINE
            override fun isAvailable() = BackendAvailability(id, true, null)
            override fun prepare(): BackendAvailability {
                engine.stop() // call ended while load was in flight
                return BackendAvailability(id, true, null)
            }
            override fun start() { started++ }
            override fun stop() { stopped++ }
            override fun pushPcm(chunk: PcmChunk) {}
        }
        engine = engine(listOf(backend))
        engine.prepare()
        assertEquals(1, stopped)

        // A new call starts after the failed/stale prepare; must not bind the stopped instance.
        engine.start()
        assertEquals("stopped candidate must not be started", 0, started)
        engine.stop()
        assertEquals("no extra stop from a never-started dead candidate", 1, stopped)
    }
}
