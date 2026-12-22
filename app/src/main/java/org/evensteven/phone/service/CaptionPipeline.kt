package org.evensteven.phone.service

import android.util.Log
import org.evensteven.phone.data.TranscriptSanitizer
import org.evensteven.phone.model.CaptionsEngine
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.TranscriptMeta
import org.evensteven.phone.sip.ActualModeEvidenceProvider
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.GapEvent
import org.evensteven.phone.sip.LegPcmWriter
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmChunkSink
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.PcmTapQueue
import org.evensteven.phone.sip.PcmTapSink
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionEngine
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.UnavailableReason
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Everything a caption backend may need from the pipeline that serves it
 * (#834): the keyed caption sink, the transcription listener for availability
 * events, and the current call generation so engine events carry the epoch the
 * store validates against.
 */
class CaptionBackendContext(
    val sink: CaptionSink,
    val listener: TranscriptionListener,
    val generation: () -> Long,
)

/**
 * #834 foundation: one per-call captions pipeline owned by
 * [UnifiedCallCoordinator] (DESIGN-A 4/4b, DESIGN-C 1/5).
 *
 * Owns the per-leg [PcmTapQueue], the active-backend [TranscriptionEngine] and
 * the [CaptionStore]. Two drain threads (one per leg - a slow FAR decoder can
 * never stall NEAR) pull the ring, resample to 16 kHz and deliver chunks to the
 * active backend (PUSH: [Transcriber.pushPcm]; PULL: [LegPcmWriter]). The debug
 * WAV sink ([debugWavSink], TranscriptTap) is fed from the same 16 kHz drain.
 *
 * Audio path: the coordinator forwards engine frames into [onPcmFrames], which
 * only copies into the ring. Everything else runs on the drain threads.
 *
 * Lifecycle: [start] on call connect, [setPaused] on hold boundaries,
 * [setNearMuted] from the mute gate, [setGeneration] on generation boundaries,
 * [stop] at call end (bounded drain runs on the drain threads, never on the
 * caller). Default-off: no pipeline is created when captions and the debug tap
 * are off, so existing paths are untouched.
 */
class CaptionPipeline(
    private val callKey: String,
    private val connectElapsedMs: Long,
    initialGeneration: Long,
    /**
     * Builds the backend list for this call. The [CaptionBackendContext] carries
     * the pipeline's store (a backend that emits keyed captions writes straight
     * into the coordinator-owned live model), its listener and the current
     * generation.
     */
    private val backendFactory: (CaptionBackendContext) -> List<Transcriber>,
    /** Explicit engine choice from settings; null keeps the legacy stub order. */
    private val requested: TranscriptionBackendId? = null,
    private val onLiveCaptions: (LiveCaptions) -> Unit = {},
    private val onUnavailable: (UnavailableReason) -> Unit = {},
    private val onGap: (GapEvent) -> Unit = {},
    private val nowMs: () -> Long,
    capacityMs: Int = 1500,
    private val debugWavSink: PcmChunkSink? = null,
    private val drainPollMs: Long = 10,
    /** Bound for the end-of-call drain (DESIGN-C 5.3: buffer + chunk + 250 ms). */
    private val stopDrainBoundMs: Long = 2000,
    /** Initial state of the captions off-switch (#834 K19). */
    private val initialCaptionsOn: Boolean = true,
    /**
     * #834 durable-sink completion: called exactly once after the bounded
     * end-of-call drain closed the backend and store. The transcript carries
     * the sanitized persisted segments and the per-call metadata header; null
     * only when building it failed (the call row is still written).
     */
    private val onFinalized: (ClosedTranscript?) -> Unit = {},
) : PcmTapSink {

    private val generation = AtomicLong(initialGeneration)
    private val running = AtomicBoolean(false)
    private val startedOnce = AtomicBoolean(false)
    private val drainDeadline = AtomicLong(Long.MAX_VALUE)

    /**
     * #834 K19 off-switch: while false the drain feeds only the debug WAV sink
     * (no backend push, no PULL writer, no caption store event) and the store
     * itself refuses caption events. [captionsEverOn] latches so a call that
     * had captions at any point still persists its transcript at call end.
     */
    private val captionsOn = AtomicBoolean(initialCaptionsOn)
    private val captionsEverOn = AtomicBoolean(initialCaptionsOn)

    private val queue = PcmTapQueue(callKey, capacityMs = capacityMs, nowMs = nowMs)

    private val store = CaptionStore(
        callKey = callKey,
        connectElapsedMs = connectElapsedMs,
        currentGeneration = { generation.get() },
        onUpdate = onLiveCaptions,
    )

    private val listener = object : TranscriptionListener {
        override fun onPartial(
            backend: TranscriptionBackendId,
            direction: PcmTapDirection,
            text: String,
        ) {
            store.onPartial(legacyKey(direction), text)
        }

        override fun onFinal(
            backend: TranscriptionBackendId,
            direction: PcmTapDirection,
            text: String,
        ) {
            store.onFinal(legacyKey(direction), text)
        }

        override fun onUnavailable(reason: UnavailableReason) {
            onUnavailable(reason)
        }

        override fun onGap(
            backend: TranscriptionBackendId,
            direction: PcmTapDirection,
            category: String,
        ) {
            store.onGap(legacyKey(direction), category)
        }
    }

    private val engine = TranscriptionEngine(
        backendFactory(CaptionBackendContext(store, listener, { generation.get() })),
        listener,
        requested,
    )

    init {
        // #834 K19: a call that begins with captions off (debug WAV tap only)
        // starts with the store gate closed; setCaptionsOn opens it.
        if (!initialCaptionsOn) store.setAccepting(false)
    }

    private val threads = ArrayList<Thread>(2)
    private val legsRunning = AtomicInteger(0)
    private val closed = CountDownLatch(1)
    private val closedFired = AtomicBoolean(false)

    /** True while the drain threads are alive. */
    val isRunning: Boolean get() = running.get()

    /**
     * Preloads the candidate backends without starting the drain threads
     * (model load happens here). Safe to call before [start]; never throws.
     */
    fun prepare() {
        engine.prepare()
    }

    /** Caption engine actually bound for this call, if any. */
    fun activeBackendId(): TranscriptionBackendId? = engine.activeBackend()?.id

    override fun tapStarted(callKey: String) {
        queue.tapStarted(callKey)
        queue.setGeneration(generation.get())
    }

    override fun onPcmFrames(
        callKey: String,
        direction: PcmTapDirection,
        samples: ShortArray,
        sampleRateHz: Int,
    ) {
        queue.onPcmFrames(callKey, direction, samples, sampleRateHz)
    }

    override fun tapStopped(callKey: String) {
        queue.tapStopped(callKey)
    }

    override fun tapPaused(callKey: String, direction: PcmTapDirection) {
        queue.tapPaused(callKey, direction)
    }

    override fun tapResumed(callKey: String, direction: PcmTapDirection) {
        queue.tapResumed(callKey, direction)
    }

    override fun tapNearMuted(callKey: String, muted: Boolean) {
        queue.tapNearMuted(callKey, muted)
    }

    override fun tapGap(
        callKey: String,
        direction: PcmTapDirection,
        droppedSamples: Long,
        sampleRateHz: Int,
    ) {
        queue.tapGap(callKey, direction, droppedSamples, sampleRateHz)
    }

    override fun tapDropped(
        callKey: String,
        direction: PcmTapDirection,
        droppedSamples: Long,
        sampleRateHz: Int,
    ) {
        queue.tapDropped(callKey, direction, droppedSamples, sampleRateHz)
    }

    /** Start the queue, bind the backend and start one drain thread per leg. */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        startedOnce.set(true)
        tapStarted(callKey)
        engine.start()
        // #834: ONE engine-identity line per call, at the single choke point
        // every backend goes through (Moonshine, ML Kit, spike stubs, test
        // fakes). Category-only: backend identity, never transcript text and
        // never the call key.
        logLine("captions engine=${captionEngineLogName(engine.activeBackend())} started")
        val hasConsumer = engine.activeBackend() != null || debugWavSink != null
        if (!hasConsumer) {
            // Nothing consumes the ring: no drain threads, honest no-op.
            finishCall()
            return
        }
        legsRunning.set(2)
        for (direction in PcmTapDirection.entries) {
            val thread = Thread({ drainLeg(direction) }, "caption-drain-$callKey-${direction.name}")
            thread.isDaemon = true
            threads.add(thread)
            thread.start()
        }
    }

    /** Pause/resume both legs (hold boundaries bump generation separately). */
    fun setPaused(paused: Boolean) {
        for (direction in PcmTapDirection.entries) {
            if (paused) tapPaused(callKey, direction) else tapResumed(callKey, direction)
        }
    }

    /** NEAR mute gate (privacy: muted microphone audio is never enqueued). */
    fun setNearMuted(muted: Boolean) {
        tapNearMuted(callKey, muted)
        // The NEAR partial is no longer being spoken: clear it now (old
        // finals stay), so muted audio never leaves a live Speaker-1 line.
        if (muted) store.clearPartial(org.evensteven.phone.model.CaptionDirection.NEAR)
    }

    /**
     * Re-anchors caption tMs at call CONNECT (K5): the pipeline is created
     * at ringing for prepare(), so without this the ring duration shifts
     * every timestamp.
     */
    fun reanchorConnect(elapsedMs: Long) {
        store.reanchorConnect(elapsedMs)
    }

    /** Coordinator generation boundary (connect, hold, resume, rebind, end). */
    fun setGeneration(value: Long) {
        generation.set(value)
        queue.setGeneration(value)
    }

    /**
     * #834 K19: apply the captions switch mid-call. OFF closes the store gate
     * first (late finals from already-decoded audio die there), stops feeding
     * the backend and closes an open PULL pipe; the debug WAV sink and the tap
     * queue keep running for their own switch. ON resumes under the caller's
     * new generation - callers bump it before re-enabling.
     */
    fun setCaptionsOn(on: Boolean) {
        captionsOn.set(on)
        if (on) captionsEverOn.set(true)
        store.setAccepting(on)
    }

    /** True when captions were on at any point of this call (persistence gate). */
    fun captionsWereOn(): Boolean = captionsEverOn.get()

    /** Decoder state for the live UI skeleton; a can't-keep-up pause is a generation boundary. */
    fun setCaptionState(state: CaptionsState) {
        if (state == CaptionsState.PAUSED_CANT_KEEP_UP) {
            // DESIGN-C 5.2/5.4: the pause is a generation boundary, so
            // callbacks for audio the decoder will never decode are dropped.
            val bumped = generation.incrementAndGet()
            queue.setGeneration(bumped)
        }
        store.setState(state)
    }

    /** Per-leg telemetry snapshot for the debug surface. */
    fun telemetry(direction: PcmTapDirection) = queue.leg(direction).telemetry()

    /** Current live captions model (tests/debug surface). */
    fun snapshotCaptions(): LiveCaptions = store.snapshot()

    /**
     * Call end: stop accepting frames, let the drain threads finish the
     * buffered audio within [stopDrainBoundMs], then close the backend and the
     * store. Never blocks the caller.
     */
    fun stop() {
        if (!startedOnce.get()) {
            // Prepared at ringing but never started (call ended before
            // connect): release the preloaded backend and the store now.
            finishCall()
            return
        }
        if (!running.compareAndSet(true, false)) return
        queue.tapStopped(callKey)
        drainDeadline.set(nowMs() + stopDrainBoundMs)
        if (legsRunning.get() == 0) finishCall()
    }

    /** Waits (tests/teardown only) until the pipeline finished closing. */
    fun awaitClosed(timeoutMs: Long): Boolean = closed.await(timeoutMs, TimeUnit.MILLISECONDS)

    private fun drainLeg(direction: PcmTapDirection) {
        val stream = queue.leg(direction)
        val sink = PcmChunkSink { chunk ->
            debugWavSink?.onChunk(chunk)
            if (captionsOn.get()) engine.pushPcm(chunk)
        }
        stream.setGapListener { gap ->
            onGap(gap)
            if (captionsOn.get()) {
                store.onGap(
                    CaptionKey(
                        callGeneration = generation.get(),
                        direction = gap.direction,
                        engineUtteranceId = 0L,
                        revision = 0,
                        capturedAtMs = gap.wallTimeMs,
                    ),
                    category = gap.reason.name,
                    spanMs = gap.droppedMs,
                )
            }
        }
        var writer: LegPcmWriter? = null
        try {
            while (true) {
                val stopping = !running.get()
                val captionsLive = captionsOn.get()
                if (!captionsLive && writer != null) {
                    // Off mid-call: EOF the PULL session so no collector thread
                    // keeps decoding already-written audio; a fresh session
                    // opens only after the switch is back on.
                    runCatching { writer?.closeForCallEnd() }
                    writer = null
                }
                val current = if (captionsLive) {
                    writer ?: engine.legWriter(callKey, direction).also { writer = it }
                } else {
                    null
                }
                val result = if (current != null) {
                    stream.drainToWriter(current, maxSamples = 2048)
                } else {
                    stream.drainToCallback(sink, maxChunks = 2)
                }
                if (result.gapsDelivered > 0) {
                    // The gap closed the writer's stream (EOF for the reader);
                    // a fresh writer/pipe is opened for post-gap audio.
                    writer = null
                }
                if (stopping) {
                    val drained = result.samplesDrained == 0 && result.gapsDelivered == 0
                    val expired = nowMs() >= drainDeadline.get()
                    if (drained || expired) break
                } else if (result.samplesDrained == 0 && result.gapsDelivered == 0) {
                    try {
                        Thread.sleep(drainPollMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                if (result.backpressured && !stopping) {
                    try {
                        Thread.sleep(drainPollMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        } finally {
            runCatching { writer?.closeForCallEnd() }
            if (legsRunning.decrementAndGet() == 0) finishCall()
        }
    }

    private fun finishCall() {
        if (!closedFired.compareAndSet(false, true)) return
        runCatching { queue.close() }
        // Capture the bound backend and its evidence BEFORE stopping it.
        val actualId = runCatching { engine.activeBackend()?.id }.getOrNull()
        val evidence = runCatching {
            (engine.activeBackend() as? ActualModeEvidenceProvider)?.actualModeEvidence()
        }.getOrNull()
        runCatching { engine.stop() }
        runCatching { store.close() }
        // #834 K19: persist only when captions were on at some point of this
        // call - the debug WAV tap alone never writes a transcript, and a
        // mid-call off leaves only the pre-off segments in the store. An empty
        // transcript is not a row either (the sheet could not show it).
        val transcript = runCatching { buildTranscript(actualId, evidence) }.getOrNull()
            ?.takeIf { captionsEverOn.get() && it.segments.isNotEmpty() }
        // Consumers (the call-history row write) see the finished transcript
        // before awaiters unblock.
        runCatching { onFinalized(transcript) }
        closed.countDown()
    }

    /**
     * #834: the finished transcript for the call log. Sanitizing (caps, gap
     * merge, clamping, seq re-base) happens here, once, on the drain thread;
     * the store only accumulated the durable sink.
     */
    private fun buildTranscript(
        actualId: TranscriptionBackendId?,
        evidence: String?,
    ): ClosedTranscript {
        val sanitized = TranscriptSanitizer.sanitize(store.persistedSegments())
        val fallbackReason = when {
            actualId == null -> "no engine available"
            requested != null && actualId != requested -> "requested engine unavailable"
            else -> null
        }
        val meta = TranscriptMeta(
            // Settings value at call start (AUTO when no explicit engine).
            requested = requested?.name ?: CaptionsEngine.AUTO.name,
            actual = actualId?.name,
            fallbackReason = fallbackReason,
            evidence = evidence,
            // RTF summary arrives with the real engines' telemetry (slice F/H);
            // never invented here.
            rtfSummary = null,
            // Post-merge persisted gap rows (the sanitizer merged same-direction
            // GAPs within 500 ms), consistent with segmentCount.
            gapCount = sanitized.segments.count { it.kind == org.evensteven.phone.model.CaptionKind.GAP },
            segmentCount = sanitized.segments.size,
            truncated = sanitized.truncated || store.persistenceOverflowed(),
        )
        return ClosedTranscript(segments = sanitized.segments, meta = meta)
    }


    /**
     * Spike-compatible key for legacy listener events that carry no utterance
     * id: one synthetic utterance per direction, revision 0.
     */
    private fun legacyKey(direction: PcmTapDirection): CaptionKey = CaptionKey(
        callGeneration = generation.get(),
        direction = direction,
        engineUtteranceId = LEGACY_UTTERANCE,
        revision = 0,
        capturedAtMs = nowMs(),
    )


    companion object {
        private const val LEGACY_UTTERANCE = -1L
    }
}

private const val CAPTION_LOG_TAG = "CaptionPipeline"

/**
 * #834 category-only logcat line. Wrapped: logging must never break the call
 * path, and JVM unit tests have no android.util.Log implementation.
 */
private fun logLine(line: String) {
    runCatching { Log.d(CAPTION_LOG_TAG, line) }
}

/**
 * #834: engine identity for the one category-only log line per call. Test
 * doubles declare real backend ids, so a class named *Fake* is reported as
 * FAKE instead of claiming a product engine; no backend bound is NONE.
 */
internal fun captionEngineLogName(backend: Transcriber?): String =
    when {
        backend == null -> "NONE"
        backend::class.simpleName?.contains("Fake", ignoreCase = true) == true -> "FAKE"
        else -> backend.id.name
    }
