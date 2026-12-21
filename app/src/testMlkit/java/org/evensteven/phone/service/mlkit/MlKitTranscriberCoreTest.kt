package org.evensteven.phone.service.mlkit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.UnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** #834: PULL transcriber core - availability, legs, provisioning decision. */
class MlKitTranscriberCoreTest {

    private fun core(
        mode: MlKitMode = MlKitMode.BASIC,
        status: () -> MlKitFeatureStatus,
        onMainThread: () -> Boolean = { false },
        downloader: MlKitModelDownloader? = null,
        downloadScope: CoroutineScope? = null,
        downloadRequested: Boolean = false,
        sink: RecordingCaptionSink = RecordingCaptionSink(),
        listener: RecordingTranscriptionListener = RecordingTranscriptionListener(),
    ) = MlKitTranscriberCore(
        mode = mode,
        sink = sink,
        listener = listener,
        generation = { 5L },
        pipeFactory = FakeLegPipeFactory(),
        sessionFactory = FakeRecognitionSessionFactory(),
        statusCheck = status,
        onMainThread = onMainThread,
        downloader = downloader,
        downloadScope = downloadScope,
        downloadRequested = downloadRequested,
        backoff = MlKitBackoffPolicy(maxRetries = 2, baseDelayMs = 1, maxDelayMs = 2),
    )

    @Test
    fun prepareMapsEveryStatusHonestly() {
        for ((status, available) in listOf(
            MlKitFeatureStatus.AVAILABLE to true,
            MlKitFeatureStatus.DOWNLOADABLE to false,
            MlKitFeatureStatus.DOWNLOADING to false,
            MlKitFeatureStatus.UNAVAILABLE to false,
            MlKitFeatureStatus.UNKNOWN to false,
        )) {
            val verdict = core(status = { status }).prepare()
            assertEquals("$status", available, verdict.available)
            if (!available) assertTrue("$status needs a reason", !verdict.reason.isNullOrBlank())
        }
    }

    @Test
    fun advancedAvailableCarriesEvidenceNeverAModeClaim() {
        val verdict = core(mode = MlKitMode.ADVANCED, status = { MlKitFeatureStatus.AVAILABLE })
            .prepare()
        assertTrue(verdict.available)
        assertEquals(TranscriptionBackendId.MLKIT_ADVANCED, verdict.backend)
        val reason = verdict.reason.orEmpty()
        assertTrue(reason, reason.contains("requested=ADVANCED"))
        assertTrue(reason, reason.contains("actual=unknown"))
    }

    @Test
    fun mainThreadReportsPendingInsteadOfBlocking() {
        val verdict = core(status = { MlKitFeatureStatus.AVAILABLE }, onMainThread = { true })
            .isAvailable()
        // #834 defect A: a pending probe is NOT availability - AUTO must defer
        // it, never bind ML Kit optimistically and never fall back afterwards.
        assertFalse(verdict.available)
        assertTrue(verdict.pending)
        assertTrue(verdict.reason.orEmpty().contains("pending"))
    }

    @Test
    fun legWriterIsNullAndReportedOnceWhenUnavailable() {
        val listener = RecordingTranscriptionListener()
        val transcriber = core(status = { MlKitFeatureStatus.UNAVAILABLE }, listener = listener)
        // K12: the verdict is probed off the drain thread (prepare on a
        // background thread); legWriter only reads the cached one.
        transcriber.prepare()
        transcriber.start()
        assertNull(transcriber.legWriter("call", PcmTapDirection.NEAR))
        assertNull(transcriber.legWriter("call", PcmTapDirection.FAR))
        assertEquals(1, listener.unavailable.size)
        assertTrue(
            (listener.unavailable[0] as UnavailableReason.Backend).reason.contains("UNAVAILABLE"),
        )
    }

    @Test
    fun twoDirectionsGetIndependentStreamsAndStopClosesThem() {
        val transcriber = core(status = { MlKitFeatureStatus.AVAILABLE })
        transcriber.prepare()
        transcriber.start()
        val near = transcriber.legWriter("call", PcmTapDirection.NEAR) as MlKitLegStream
        val far = transcriber.legWriter("call", PcmTapDirection.FAR) as MlKitLegStream
        assertNotSame(near, far)
        near.write(ShortArray(160) { 1 }, 0, 160)
        far.write(ShortArray(160) { 2 }, 0, 160)
        transcriber.stop()
        assertTrue(near.awaitTerminated(2_000))
        assertTrue(far.awaitTerminated(2_000))
    }

    @Test
    fun legWriterNeverProbesStatusOnTheDrainThread() {
        var probes = 0
        val transcriber = core(status = { probes++; MlKitFeatureStatus.AVAILABLE })
        transcriber.start()
        // No cached verdict: the writer is null and the probe is NOT run on
        // this (drain) thread - it is kicked on the background scope instead.
        assertNull(transcriber.legWriter("call", PcmTapDirection.NEAR))
        assertEquals(0, probes)
        transcriber.prepare()
        assertEquals(1, probes)
        assertNotNull(transcriber.legWriter("call", PcmTapDirection.NEAR))
    }

    @Test
    fun legWriterIsNullBeforeStart() {
        val transcriber = core(status = { MlKitFeatureStatus.AVAILABLE })
        assertNull(transcriber.legWriter("call", PcmTapDirection.NEAR))
    }

    @Test
    fun downloadOnlyRunsWhenExplicitlyRequested() {
        val calls = AtomicInteger(0)
        val downloader = MlKitModelDownloader {
            calls.incrementAndGet()
            flowOf(
                MlKitDownloadStatus.Started(1_000),
                MlKitDownloadStatus.Progress(500),
                MlKitDownloadStatus.Completed,
            )
        }
        val scope = CoroutineScope(Dispatchers.Unconfined)

        val notRequested = core(
            status = { MlKitFeatureStatus.DOWNLOADABLE },
            downloader = downloader,
            downloadScope = scope,
            downloadRequested = false,
        )
        assertFalse(notRequested.prepare().available)
        assertEquals(0, calls.get())

        val requested = core(
            status = { MlKitFeatureStatus.DOWNLOADABLE },
            downloader = downloader,
            downloadScope = scope,
            downloadRequested = true,
        )
        val verdict = requested.prepare()
        assertEquals(1, calls.get())
        assertTrue(verdict.reason.orEmpty(), verdict.available)
    }

    @Test
    fun failedDownloadStaysUnavailableWithVerbatimReason() {
        val downloader = MlKitModelDownloader {
            flowOf(MlKitDownloadStatus.Failed("UNAVAILABLE: Unable to resolve host example"))
        }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val transcriber = core(
            status = { MlKitFeatureStatus.DOWNLOADABLE },
            downloader = downloader,
            downloadScope = scope,
            downloadRequested = true,
        )
        val verdict = transcriber.prepare()
        assertFalse(verdict.available)
        assertTrue(
            verdict.reason.orEmpty(),
            verdict.reason.orEmpty().contains("Unable to resolve host example"),
        )
    }

    @Test
    fun idFollowsTheMode() {
        assertEquals(
            TranscriptionBackendId.MLKIT_BASIC,
            core(mode = MlKitMode.BASIC, status = { MlKitFeatureStatus.AVAILABLE }).id,
        )
        assertEquals(
            TranscriptionBackendId.MLKIT_ADVANCED,
            core(mode = MlKitMode.ADVANCED, status = { MlKitFeatureStatus.AVAILABLE }).id,
        )
    }
}
