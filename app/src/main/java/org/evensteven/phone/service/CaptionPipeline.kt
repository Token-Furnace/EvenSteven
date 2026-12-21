package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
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
) : PcmTapSink {

    private val generation = AtomicLong(initialGeneration)
    private val running = AtomicBoolean(false)
    private val drainDeadline = AtomicLong(Long.MAX_VALUE)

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

    private val threads = ArrayList<Thread>(2)
    private val legsRunning = AtomicInteger(0)
    private val closed = CountDownLatch(1)
    private val closedFired = AtomicBoolean(false)

    /** True while the drain threads are alive. */
    val isRunning: Boolean get() = running.get()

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

    /** Start the queue, bind the backend and start one drain thread per leg. */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        tapStarted(callKey)
        engine.start()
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
    }

    /** Coordinator generation boundary (connect, hold, resume, rebind, end). */
    fun setGeneration(value: Long) {
        generation.set(value)
        queue.setGeneration(value)
    }

    /** Decoder state for the live UI skeleton. */
    fun setCaptionState(state: CaptionsState) {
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
            engine.pushPcm(chunk)
        }
        stream.setGapListener { gap ->
            onGap(gap)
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
        var writer: LegPcmWriter? = null
        try {
            while (true) {
                val stopping = !running.get()
                val current = writer ?: engine.legWriter(callKey, direction).also { writer = it }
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
        runCatching { engine.stop() }
        runCatching { store.close() }
        closed.countDown()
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
