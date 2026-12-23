package org.evensteven.phone.service.mlkit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.LegPcmWriter
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.PullTranscriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.UnavailableReason
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ML Kit speech backend on the foundation PULL contract (#834, DESIGN-D 4.2
 * option A + C): one instance per mode (BASIC or ADVANCED is fixed per
 * instance), one [MlKitLegStream] per leg and stream.
 *
 * Provisioning is explicit: [prepare] only runs `checkStatus()` and never
 * downloads unless the caller asked for provisioning (a settings action);
 * the recognition path itself is offline by design and has no cloud fallback.
 *
 * Honesty rules: only `checkStatus == AVAILABLE` is available; ADVANCED reasons
 * always say `requested=ADVANCED actual=unknown` because no ML Kit API reports
 * the mode actually used; a missing Speech Services/AICore degrades to a typed
 * [UnavailableReason.Backend], never a crash.
 *
 * Threading: `checkStatus()` is a suspend call in the SDK, so the full build
 * provides a blocking bridge. On the main thread availability is reported as
 * "pending" (optimistic start with an explicit reason); the real check runs
 * where blocking is allowed - the drain thread that asks for a leg writer.
 */
class MlKitTranscriberCore(
    private val mode: MlKitMode,
    private val sink: CaptionSink,
    private val listener: TranscriptionListener,
    private val generation: () -> Long,
    private val pipeFactory: LegPipeFactory,
    private val sessionFactory: RecognitionSessionFactory,
    private val statusCheck: () -> MlKitFeatureStatus,
    private val onMainThread: () -> Boolean = { false },
    /**
     * K12: where the (blocking) checkStatus probe runs. Never the caption
     * drain thread: the verdict is cached and the drain only reads it.
     */
    private val probeScope: CoroutineScope? = null,
    /** Short evidence string for availability reasons (versions; never text). */
    private val deviceEvidence: () -> String = { "" },
    private val downloader: MlKitModelDownloader? = null,
    private val downloadScope: CoroutineScope? = null,
    private val downloadRequested: Boolean = false,
    private val errorSink: MlKitErrorSink = MlKitErrorSink { },
    private val backoff: MlKitBackoffPolicy = MlKitBackoffPolicy(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val streamQueueChunks: Int = MlKitLegStream.DEFAULT_QUEUE_CHUNKS,
    private val flushTimeoutMs: Long = MlKitLegStream.DEFAULT_FLUSH_TIMEOUT_MS,
) : PullTranscriber {

    override val id: TranscriptionBackendId get() = mode.backendId

    private val legs = ConcurrentHashMap<String, MlKitLegStream>()
    private val utteranceCounters = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
    private val prepareLock = Any()
    private val unavailableReported = AtomicBoolean(false)
    private var downloadJob: Job? = null

    @Volatile
    private var prepared: BackendAvailability? = null

    @Volatile
    private var lastStatus: MlKitFeatureStatus = MlKitFeatureStatus.UNKNOWN

    @Volatile
    private var started: Boolean = false

    @Volatile
    private var downloadDetail: String? = null

    private val probeLock = Any()

    @Volatile
    private var probeRunning: Boolean = false

    override fun isAvailable(): BackendAvailability {
        prepared?.let { return it }
        // Not the drain thread: prepare() runs on the pipeline's background
        // scope at ringing, where the blocking probe is allowed (K12).
        return if (onMainThread()) pendingVerdict() else checkNow()
    }

    /**
     * Non-blocking cached verdict (#834): null while the suspending checkStatus
     * probe is still in flight. The drain-thread retry path reads this only -
     * it must never run a blocking probe on a drain thread (K12).
     */
    override fun peekAvailability(): BackendAvailability? = prepared

    override val availabilityPeekSupported: Boolean get() = true

    override fun prepare(): BackendAvailability {
        prepared?.let { return it }
        return if (onMainThread()) pendingVerdict() else checkNow()
    }

    /**
     * Runs checkStatus on the probe scope (Dispatchers.Default), never on the
     * caller/drain thread (K12). Without a scope (unit tests) the caller's
     * thread is the only option and is used directly.
     */
    private fun kickStatusProbe() {
        if (prepared != null || probeRunning) return
        // No scope (unit tests): never probe on the caller/drain thread.
        // prepare() on a background thread is the only probe path then.
        val scope = probeScope ?: return
        synchronized(probeLock) {
            if (probeRunning || prepared != null) return
            probeRunning = true
        }
        scope.launch {
            try {
                checkNow()
            } finally {
                synchronized(probeLock) { probeRunning = false }
                // #834: the cached verdict just changed; the engine retries its
                // deferred AUTO candidates on this event instead of polling.
                runCatching { listener.onBackendAvailabilityChanged(id) }
            }
        }
    }

    override fun start() {
        started = true
    }

    override fun stop() {
        started = false
        val streams = legs.values.toList()
        legs.clear()
        streams.forEach { it.requestClose(discardPending = false, wait = false) }
        streams.forEach {
            if (!it.awaitTerminated(flushTimeoutMs)) {
                it.requestClose(discardPending = false, wait = true)
            }
        }
        downloadJob?.cancel()
        downloadJob = null
    }

    override fun legWriter(callKey: String, direction: PcmTapDirection): LegPcmWriter? {
        if (!started) return null
        // K12: never block the drain thread on checkStatus. The probe runs on
        // the probe scope; while it is in flight the pipeline simply retries
        // on its next drain pass (no writer yet, no frames lost - the queue
        // keeps them).
        val verdict = prepared
        if (verdict == null) {
            kickStatusProbe()
            return null
        }
        if (!verdict.available) {
            if (unavailableReported.compareAndSet(false, true)) {
                listener.onUnavailable(
                    UnavailableReason.Backend(id, verdict.reason ?: "unavailable"),
                )
            }
            return null
        }
        val key = legKey(callKey, direction)
        val emitter = MlKitCaptionEmitter(
            sink = sink,
            listener = listener,
            backendId = id,
            direction = direction,
            generation = generation,
            nowMs = nowMs,
            utteranceCounter = utteranceCounters.computeIfAbsent(key) { java.util.concurrent.atomic.AtomicLong(0L) },
        )
        val stream = MlKitLegStream(
            direction = direction,
            mode = mode,
            emitter = emitter,
            pipeFactory = pipeFactory,
            sessionFactory = sessionFactory,
            status = { lastStatus },
            errorSink = errorSink,
            backoff = backoff,
            nowMs = nowMs,
            queueCapacityChunks = streamQueueChunks,
            flushTimeoutMs = flushTimeoutMs,
        )
        legs.put(key, stream)?.retire()
        return stream
    }

    /** Last observed `FeatureStatus` (evidence for records; never a mode claim). */
    fun lastFeatureStatus(): MlKitFeatureStatus = lastStatus

    /**
     * Honest verdict while the suspending checkStatus has not answered: NOT
     * available yet. Binding it optimistically is exactly the S20 defect (AUTO
     * picked Advanced without AICore and never fell back). The engine defers a
     * pending backend instead. The probe is kicked here so a call started
     * without a ringing prepare still gets an answer.
     */
    private fun pendingVerdict(): BackendAvailability {
        kickStatusProbe()
        return BackendAvailability(
            backend = id,
            available = false,
            reason = "checkStatus pending: the SDK status call is suspending and runs on a " +
                "background scope; the engine defers this backend until the verdict is cached",
            pending = true,
        )
    }

    private fun checkNow(): BackendAvailability {
        prepared?.let { return it }
        synchronized(prepareLock) {
            prepared?.let { return it }
            val status = runCatching { statusCheck() }.getOrElse { MlKitFeatureStatus.UNKNOWN }
            lastStatus = status
            if (
                status == MlKitFeatureStatus.DOWNLOADABLE &&
                downloadRequested &&
                downloader != null &&
                downloadScope != null &&
                downloadJob == null
            ) {
                startDownload(downloader, downloadScope)
                // An eagerly-completing download (unconfined test dispatcher)
                // already published its verdict: return that, not a stale one.
                prepared?.let { return it }
            }
            val verdict = MlKitAvailability.verdict(
                mode,
                status,
                downloadRequested,
                detail = listOfNotNull(
                    downloadDetail,
                    deviceEvidence().takeIf { it.isNotBlank() },
                ).joinToString("; ").takeIf { it.isNotBlank() },
            )
            // While an explicit download runs, keep the verdict fresh from the
            // download collector instead of caching a stale DOWNLOADABLE.
            if (status == MlKitFeatureStatus.AVAILABLE || downloadJob == null) prepared = verdict
            return verdict
        }
    }

    private fun startDownload(downloader: MlKitModelDownloader, scope: CoroutineScope) {
        downloadDetail = "download requested"
        downloadJob = scope.launch {
            try {
                downloader.download().collect { status ->
                    when (status) {
                        is MlKitDownloadStatus.Started -> {
                            downloadDetail = "download started bytes=${status.bytesToDownload}"
                            prepared = MlKitAvailability.verdict(
                                mode, MlKitFeatureStatus.DOWNLOADING, true, downloadDetail,
                            )
                        }

                        is MlKitDownloadStatus.Progress -> {
                            downloadDetail = "downloaded ${status.totalBytesDownloaded} bytes"
                            prepared = MlKitAvailability.verdict(
                                mode, MlKitFeatureStatus.DOWNLOADING, true, downloadDetail,
                            )
                        }

                        MlKitDownloadStatus.Completed -> {
                            downloadDetail = "download completed"
                            prepared = MlKitAvailability.verdict(
                                mode, MlKitFeatureStatus.AVAILABLE, true, downloadDetail,
                            )
                        }

                        is MlKitDownloadStatus.Failed -> {
                            downloadDetail = "download failed: ${status.message}"
                            prepared = MlKitAvailability.verdict(
                                mode, MlKitFeatureStatus.DOWNLOADABLE, true, downloadDetail,
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                downloadDetail = "download failed: ${failure.message ?: failure.javaClass.simpleName}"
                prepared = MlKitAvailability.verdict(
                    mode, MlKitFeatureStatus.DOWNLOADABLE, true, downloadDetail,
                )
            }
        }
    }

    private fun legKey(callKey: String, direction: PcmTapDirection): String =
        "$callKey\u0001${direction.name}"
}
