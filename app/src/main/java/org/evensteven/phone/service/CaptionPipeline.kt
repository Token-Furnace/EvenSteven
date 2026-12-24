package org.evensteven.phone.service

import android.util.Log
import org.evensteven.phone.data.TranscriptSanitizer
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.CaptionsEngine
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.SideCaptions
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.TranscriptMeta
import org.evensteven.phone.sip.ActualModeEvidenceProvider
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.DrainResult
import org.evensteven.phone.sip.GapEvent
import org.evensteven.phone.sip.LegPcmWriter
import org.evensteven.phone.sip.LegRtfSnapshot
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmChunkSink
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.PcmTapQueue
import org.evensteven.phone.sip.PcmTapSink
import org.evensteven.phone.sip.PullTranscriber
import org.evensteven.phone.sip.RtfSnapshot
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionEngine
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.UnavailableReason
import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventSanitizer
import java.util.Locale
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
    /**
     * #834 caption event stream: exactly the events the store accepted, plus
     * the audio-health alarms, each already carrying this call's key and the
     * bound engine id. The coordinator routes it through the existing
     * EvenStevenEvents emitter (master-switch gated); the default drops them
     * in tests and for callers that do not want the stream.
     */
    private val onCaptionEvent: (EvenStevenEvent.Caption) -> Unit = {},
    /** Which sides are captioned, and whether one side is saved; see [setPlan]. */
    initialPlan: CaptionPlan = CaptionPlan.of(CaptionSpeed.UNKNOWN, SlowPhoneCaptions.ASK),
    /** Where the saved side goes under SAVE_FOR_LATER. Its owner commits or discards it. */
    private val savedAudio: NearAudioLeg? = null,
    /** On a drain thread: whether [side] is really being saved now. */
    private val onSaving: (CaptionDirection, Boolean) -> Unit = { _, _ -> },
    /** Both sides at once are too slow here. On a decoder thread, at most once. */
    private val onFallingBehind: () -> Unit = {},
) : PcmTapSink {

    @Volatile
    private var plan: CaptionPlan = initialPlan

    /**
     * Per side, when a side that was LIVE went off, until that side's drain
     * thread has handed the engine everything captured before that; absent
     * when the side did not just go off. Written under [offLock].
     */
    private val offAtMs = java.util.EnumMap<PcmTapDirection, Long>(PcmTapDirection::class.java)
    private val offLock = Any()

    /**
     * Per side, when saving of that side may start: audio from before the user
     * agreed can still be in the ring and must not be saved. Written under [offLock].
     */
    private val saveFromMs = java.util.EnumMap<PcmTapDirection, Long>(PcmTapDirection::class.java)

    /** Speech with no text coming, per side, until the transcript says so; see [NearSpeechSpans]. */
    private val lost = PcmTapDirection.entries.associateWith { NearSpeechSpans() }

    /** Counts plan changes, so that the drain thread also notices a quick there and back. */
    private val planVersion = AtomicInteger(0)

    private fun decodes(direction: PcmTapDirection): Boolean =
        plan.side(direction.captionDirection()) == SideCaptions.LIVE

    private fun offAt(direction: PcmTapDirection): Long? = synchronized(offLock) { offAtMs[direction] }

    private fun saveFrom(direction: PcmTapDirection): Long =
        synchronized(offLock) { saveFromMs[direction] } ?: INITIAL_SAVE_FROM_MS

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

    /**
     * #834: bound backend id for event annotation, captured once at [start]
     * (the backend never changes mid-call). Null before start or when no
     * backend was available - the event stays honest with engine=null.
     */
    @Volatile
    private var activeEngineId: String? = null

    /**
     * #834 audio-health detector: engine-agnostic, fed from the drain chunks
     * (PUSH sink or PULL writer wrapper) and the seam gap listener. It only
     * alarms when captions are on; the store is the text source.
     */
    private val health: CaptionHealthDetector = CaptionHealthDetector(
        nowMs = nowMs,
        onSpeechNoText = { alarm ->
            // No bound engine means no text can ever appear; the engine_stalled
            // event already says why, so the health alarm would only duplicate it.
            if (captionsOn.get() && activeEngineId != null) {
                emitCaption(
                    EvenStevenEvent.Caption(
                        tMono = 0L,
                        tWall = 0L,
                        screen = CAPTION_SCREEN,
                        call = EvenStevenEventSanitizer.sanitizeCallId(callKey),
                        kind = EvenStevenEvent.Caption.KIND_SPEECH_NO_TEXT,
                        side = when (alarm.direction) {
                            PcmTapDirection.NEAR -> EvenStevenEvent.Caption.SIDE_NEAR
                            PcmTapDirection.FAR -> EvenStevenEvent.Caption.SIDE_FAR
                        },
                        startMs = store.callMs(alarm.windowStartMs),
                        endMs = store.callMs(alarm.windowEndMs),
                        rmsDbfs = alarm.rmsDbfs,
                        droppedMs = alarm.droppedMs,
                        gapCount = alarm.gapCount,
                    ),
                )
            }
        },
    )

    private val store: CaptionStore = CaptionStore(
        callKey = callKey,
        connectElapsedMs = connectElapsedMs,
        currentGeneration = { generation.get() },
        onUpdate = onLiveCaptions,
        onCaptionEvent = { event ->
            when (event.kind) {
                EvenStevenEvent.Caption.KIND_PARTIAL,
                EvenStevenEvent.Caption.KIND_FINAL -> when (event.side) {
                    EvenStevenEvent.Caption.SIDE_NEAR -> health.onText(PcmTapDirection.NEAR)
                    EvenStevenEvent.Caption.SIDE_FAR -> health.onText(PcmTapDirection.FAR)
                }

                // Loss attribution only for gaps the store ACCEPTED, so the
                // alarm's droppedMs/gapCount can never include a dropped event.
                EvenStevenEvent.Caption.KIND_GAP,
                EvenStevenEvent.Caption.KIND_ENGINE_STALLED -> when (event.side) {
                    EvenStevenEvent.Caption.SIDE_NEAR ->
                        health.onGap(PcmTapDirection.NEAR, event.droppedMs ?: 0L)
                    EvenStevenEvent.Caption.SIDE_FAR ->
                        health.onGap(PcmTapDirection.FAR, event.droppedMs ?: 0L)
                }
            }
            emitCaption(event)
        },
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
            if (captionsOn.get()) {
                val (engine, reasonToken) = when (reason) {
                    is UnavailableReason.Backend ->
                        reason.backend.name to "unavailable_${reason.backend.name.lowercase()}"
                    UnavailableReason.AllBackends -> null to "all_backends"
                }
                emitCaption(
                    EvenStevenEvent.Caption(
                        tMono = 0L,
                        tWall = 0L,
                        screen = CAPTION_SCREEN,
                        call = EvenStevenEventSanitizer.sanitizeCallId(callKey),
                        kind = EvenStevenEvent.Caption.KIND_ENGINE_STALLED,
                        reason = reasonToken,
                        engine = engine,
                    ),
                )
            }
            // No engine at all: the captions region says so instead of looking
            // live forever. A single backend's report first goes through the
            // engine's AUTO fallback; only the final AllBackends is terminal.
            if (reason == UnavailableReason.AllBackends) {
                store.setState(CaptionsState.UNAVAILABLE)
            }
            engine.onBackendUnavailable(reason)
            // Qualified on purpose: a bare onUnavailable(reason) in here is THIS
            // method again (endless recursion on the main thread), not the
            // constructor's callback of the same name.
            this@CaptionPipeline.onUnavailable(reason)
        }

        override fun onBackendAvailabilityChanged(backend: TranscriptionBackendId) {
            // A deferred AUTO candidate's async probe answered: bind it now if
            // it is provably available and surface the ACTUAL engine.
            engine.onBackendAvailabilityChanged(backend)
            val bound = engine.activeBackend()
            if (bound != null) {
                store.setState(CaptionsState.LIVE)
                logLine("captions engine=${captionEngineLogName(bound)} bound")
            }
        }

        override fun onGap(
            backend: TranscriptionBackendId,
            direction: PcmTapDirection,
            category: String,
        ) {
            store.onGap(legacyKey(direction), category)
        }
    }

    // Explicit type: the listener above refers back to this engine, so
    // inference alone is recursive (the probe callback closes the loop).
    private val engine: TranscriptionEngine = TranscriptionEngine(
        backendFactory(CaptionBackendContext(backendSink(), listener, { generation.get() })),
        listener,
        requested,
    )

    init {
        // #834 K19: a call that begins with captions off (debug WAV tap only)
        // starts with the store gate closed; setCaptionsOn opens it.
        if (!initialCaptionsOn) store.setAccepting(false)
        // Audio from before the pipeline existed can still be in the ring: it is not saved.
        synchronized(offLock) {
            PcmTapDirection.entries.forEach { saveFromMs[it] = nowMs() }
        }
        PcmTapDirection.entries.forEach { engine.setDecoding(it, decodes(it)) }
    }

    /** The store, plus the pipeline's own interest in how fast the decoder is. */
    private fun backendSink(): CaptionSink = object : CaptionSink by store {
        override fun onKeepUpPause(direction: PcmTapDirection, paused: Boolean) {
            // A side that was just switched off is not paused.
            store.onKeepUpPause(direction, paused && decodes(direction))
        }

        override fun onFallingBehind() = this@CaptionPipeline.onFallingBehind()
    }

    /**
     * Changes how this call is captioned from now on. Any thread. The drain
     * threads open and delete the saved audio, because both use the disk.
     *
     * A side leaves LIVE only because the phone fell behind (or the user
     * changed the plan). Its audio from before now can still be in the ring:
     * the engine gets that first and is switched off after it, so all
     * undecoded words are under its one gap and saving starts where the gap
     * ends. Saving the other side than before discards what was saved so
     * far - the savers below do that, never on this thread.
     */
    fun setPlan(value: CaptionPlan) {
        if (value == plan) return
        val atMs = nowMs()
        synchronized(offLock) {
            // Before the plan: the drain thread must not see the new plan with the old time.
            for (direction in PcmTapDirection.entries) {
                val captionDirection = direction.captionDirection()
                if (value.side(captionDirection) == SideCaptions.SAVE_FOR_LATER) {
                    saveFromMs[direction] = atMs
                }
                if (value.side(captionDirection) == SideCaptions.LIVE) {
                    offAtMs.remove(direction)
                } else if (plan.side(captionDirection) == SideCaptions.LIVE) {
                    offAtMs[direction] = atMs
                }
            }
            plan = value
            planVersion.incrementAndGet()
            for (direction in PcmTapDirection.entries) {
                val on = decodes(direction)
                // A side that just went off keeps decoding until its drain
                // thread handed over everything from before the switch.
                if (offAtMs[direction] == null) engine.setDecoding(direction, on)
                if (!on) store.onKeepUpPause(direction, false)
            }
        }
        for (direction in PcmTapDirection.entries) {
            if (!decodes(direction)) store.clearPartial(direction.captionDirection())
        }
    }

    /**
     * The transcript says where words of [direction] are missing. Not when the
     * user chose to have no such side: then its absence is what was asked for.
     */
    private fun markLost(direction: PcmTapDirection) {
        if (plan.side(direction.captionDirection()) == SideCaptions.NONE && !plan.ask) return
        for (span in lost.getValue(direction).take()) {
            store.onLateGap(
                CaptionKey(
                    callGeneration = generation.get(),
                    direction = direction,
                    engineUtteranceId = 0L,
                    revision = 0,
                    capturedAtMs = span.first,
                ),
                category = if (direction == PcmTapDirection.NEAR) "near_off" else "far_off",
                spanMs = span.last - span.first,
            )
        }
    }

    /** [direction]'s drain thread: the ring has nothing more from before the switch. */
    private fun finishOff(direction: PcmTapDirection) {
        if (offAt(direction) == null) return
        synchronized(offLock) {
            if (offAtMs.remove(direction) == null) return
            engine.setDecoding(direction, false)
        }
    }

    private fun PcmTapDirection.captionDirection(): CaptionDirection = when (this) {
        PcmTapDirection.NEAR -> CaptionDirection.NEAR
        PcmTapDirection.FAR -> CaptionDirection.FAR
    }

    /**
     * One side's drain thread: follows the plan for that side. One try per
     * change of plan, so a phone without room is not asked again every few
     * milliseconds. Both sides have a saver; only the saved side's opens
     * audio, and changing the saved side discards the old file.
     */
    private inner class SideSaver(
        private val audio: NearAudioLeg,
        private val direction: PcmTapDirection,
    ) {
        private var seenVersion = -1
        private var saving = false
        private val saved = NearSpeechSpans()

        fun followPlan() {
            val version = planVersion.get()
            if (version == seenVersion) return
            val captionDirection = direction.captionDirection()
            val wanted = plan.savedSide == captionDirection
            // Captions off: nothing is opened, but what was saved before stays.
            if (wanted && !captionsOn.get()) return
            seenVersion = version
            val before = saving
            if (before) {
                // Any plan change while saving closes this side's file first:
                // taking the answer back deletes the audio even when it is
                // given again at once, and moving saving to the other side
                // must never leave a mixed file. Stops only this side's file:
                // the other side's saver may already have opened the new one.
                audio.stopSaving(captionDirection)
                lost.getValue(direction).addAll(saved.take())
                saving = false
            }
            if (wanted) {
                saving = audio.startSaving(captionDirection)
                onSaving(captionDirection, saving)
            } else if (before) {
                onSaving(captionDirection, false)
            }
        }

        /** Whether [chunk] was saved. Muted/hold audio never reaches here. */
        fun onChunk(chunk: PcmChunk): Boolean {
            if (!saving ||
                plan.side(direction.captionDirection()) != SideCaptions.SAVE_FOR_LATER ||
                chunk.capturedAtMs < saveFrom(direction)
            ) {
                return false
            }
            audio.append(store.callMs(chunk.capturedAtMs), chunk.samples)
            saved.add(chunk)
            return true
        }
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
        // #834: the bound backend never changes mid-call; capture it once for
        // event annotation (null stays null - never a fabricated engine).
        activeEngineId = engine.activeBackend()?.id?.name
        // #834: ONE engine-identity line per call, at the single choke point
        // every backend goes through (Moonshine, ML Kit, spike stubs, test
        // fakes). Category-only: backend identity, never transcript text and
        // never the call key.
        logLine("captions engine=${captionEngineLogName(engine.activeBackend())} started")
        val hasConsumer = engine.activeBackend() != null || debugWavSink != null ||
            (captionsOn.get() && engine.canStillBind())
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
        // #1041: finalize any open caption lines before the generation advances,
        // so words spoken just before hold are saved to the transcript.
        // Finalize only when the generation actually changes: a no-op setGeneration
        // (same value) must not re-finalize lines that were already saved.
        // The store's currentGeneration() still returns the old generation at this
        // point, so onFinal's generation acceptance check passes for the keys we
        // build here. After getAndSet advances the generation, old-generation
        // results are dropped by the stale-drop gate (keeps test 3).
        val oldGeneration = generation.get()
        if (value != oldGeneration) {
            store.finalizeOpenPartials()
        }
        val changed = generation.getAndSet(value) != value
        queue.setGeneration(value)
        // A generation boundary starts a new caption epoch: never let a
        // speech window or alarm from the old one bleed into the new one.
        if (changed) health.reset()
    }

    /**
     * #834 K19: apply the captions switch mid-call. OFF closes the store gate
     * first (late finals from already-decoded audio die there), stops feeding
     * the backend and closes an open PULL pipe; the debug WAV sink and the tap
     * queue keep running for their own switch. ON resumes under the caller's
     * new generation - callers bump it before re-enabling.
     */
    fun setCaptionsOn(on: Boolean) {
        if (on && !captionsOn.get()) {
            // Audio heard while captions were off is not saved retroactively.
            val atMs = nowMs()
            synchronized(offLock) {
                PcmTapDirection.entries.forEach { saveFromMs[it] = atMs }
            }
        }
        if (!on) {
            markLost(PcmTapDirection.NEAR)
            markLost(PcmTapDirection.FAR)
        } // the store takes nothing after this
        captionsOn.set(on)
        if (on) captionsEverOn.set(true)
        store.setAccepting(on)
        // Captions off is a hard stop for the health stream too: no alarm from
        // audio heard while captions were off, no stale window after re-enable.
        if (!on) health.reset()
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
            health.reset()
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
        // One saver per side, each following the plan for its own side; only
        // the saved side's saver opens audio. This leg's thread never waits
        // for the other leg, so the live side cannot stall on saving.
        val saver = savedAudio?.let { SideSaver(it, direction) }
        val sink = PcmChunkSink { chunk ->
            debugWavSink?.onChunk(chunk)
            val saved = captionsOn.get() && saver?.onChunk(chunk) == true
            val offAt = offAt(direction)
            val beforeOff = offAt != null && chunk.capturedAtMs < offAt
            if (offAt != null && !beforeOff) finishOff(direction)
            if (captionsOn.get() && (decodes(direction) || beforeOff)) {
                // #834 health detector: same chunks the backend gets, before
                // the backend sees them, so a slow decoder cannot hide speech.
                health.onAudio(chunk.direction, chunk.samples, chunk.capturedAtMs)
                engine.pushPcm(chunk)
                markLost(direction)
            } else if (saved) {
                markLost(direction)
            } else if (captionsOn.get()) {
                lost.getValue(direction).add(chunk)
            }
        }
        stream.setGapListener { gap ->
            onGap(gap)
            // A side that is neither captioned nor saved loses no words.
            val inTranscript = decodes(direction) ||
                (saver != null && plan.side(direction.captionDirection()) == SideCaptions.SAVE_FOR_LATER)
            if (captionsOn.get() && inTranscript) {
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
                // Non-blocking, rate-limited: give a deferred AUTO candidate a
                // chance with its cached verdict before draining this pass.
                engine.retryPending()
                val stopping = !running.get()
                saver?.followPlan()
                val captionsLive = captionsOn.get() && decodes(direction)
                if (!captionsLive && writer != null) {
                    // Off mid-call: EOF the PULL session so no collector thread
                    // keeps decoding already-written audio; a fresh session
                    // opens only after the switch is back on.
                    runCatching { writer?.closeForCallEnd() }
                    writer = null
                }
                val current = if (captionsLive) {
                    writer ?: engine.legWriter(callKey, direction)?.let { raw ->
                        // #834: ML Kit-style PULL backends never pass through
                        // the chunk sink, so level-tap the samples the writer
                        // actually accepted - the detector stays engine-agnostic.
                        LevelTapWriter(raw) { samples, offset, count ->
                            health.onAudio(direction, samples, offset, count, nowMs())
                        }
                    }.also { writer = it }
                } else {
                    null
                }
                // Read before draining: an empty ring must be from after the switch.
                val goesOff = offAt(direction) != null
                val result = if (current != null) {
                    stream.drainToWriter(current, maxSamples = 2048)
                } else if (captionsLive && engine.activeBackend() is PullTranscriber) {
                    // A PULL backend is bound but its leg writer is not ready:
                    // never drain the ring into a push no-op (that is silent
                    // loss). The audio stays in the ring; a ring overflow is
                    // surfaced as a [gap] by the seam itself.
                    DrainResult(0, 0, 0, false)
                } else {
                    stream.drainToCallback(sink, maxChunks = 2)
                }
                if (goesOff && result.samplesDrained == 0 && result.gapsDelivered == 0) finishOff(direction)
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
            runCatching { markLost(direction) }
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
        // #834 RTF telemetry: also read before stop() - a backend may release
        // its counters with the decoder. Cheap atomic read, never audio thread.
        val rtf = runCatching { engine.activeBackend()?.rtfSnapshot() }.getOrNull()
        runCatching { engine.stop() }
        runCatching { store.close() }
        // #834 K19: persist only when captions were on at some point of this
        // call - the debug WAV tap alone never writes a transcript, and a
        // mid-call off leaves only the pre-off segments in the store. An empty
        // transcript is not a row either (the sheet could not show it).
        val transcript = runCatching { buildTranscript(actualId, evidence, rtf) }.getOrNull()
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
        rtf: RtfSnapshot?,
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
            // #834 RTF telemetry: real per-leg measurement from the backend
            // (format documented at [formatRtfSummary]); null when it
            // measured nothing - never invented.
            rtfSummary = formatRtfSummary(rtf),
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


    /**
     * #834: one caption event to the app sink, annotated with the bound
     * backend id. The store already filled call/side/kind/times; the engine is
     * the one fact only the pipeline knows. Engine-health events additionally
     * carry the backend's RTF when it measures one ([rtfForEvent]); every other
     * event keeps rtf=null - a text event is not an RTF measurement.
     */
    private fun emitCaption(event: EvenStevenEvent.Caption) {
        val annotated = event.copy(engine = event.engine ?: activeEngineId)
        val enriched =
            if (annotated.kind == EvenStevenEvent.Caption.KIND_ENGINE_STALLED && annotated.rtf == null) {
                annotated.copy(rtf = rtfForEvent(annotated.side))
            } else {
                annotated
            }
        onCaptionEvent(enriched)
    }

    /**
     * #834: the RTF behind an engine-health event, from the same call-to-date
     * snapshot that fills the transcript metadata: the event's own side when it
     * has one, else the combined headroom metric (DESIGN-B 6.3), falling back
     * to the only measured leg. Null when the bound backend measures nothing -
     * ML Kit stays honest with rtf=null, never a fabricated number.
     */
    private fun rtfForEvent(side: String?): Float? {
        val snapshot = runCatching { engine.activeBackend()?.rtfSnapshot() }.getOrNull() ?: return null
        val value = when (side) {
            EvenStevenEvent.Caption.SIDE_NEAR -> snapshot.near?.rtf
            EvenStevenEvent.Caption.SIDE_FAR -> snapshot.far?.rtf
            else -> snapshot.combined ?: snapshot.near?.rtf ?: snapshot.far?.rtf
        } ?: return null
        return value.takeIf { it.isFinite() }?.toFloat()
    }

    companion object {
        private const val LEGACY_UTTERANCE = -1L

        /** Only used before the init block seeded [saveFromMs]; never actually lower than a chunk time. */
        private const val INITIAL_SAVE_FROM_MS = Long.MIN_VALUE
    }
}

/** Emitting surface token for caption events (matches the store's). */
private const val CAPTION_SCREEN = "incall"

private const val CAPTION_LOG_TAG = "CaptionPipeline"

/**
 * #834 PULL-path level tap: forwards to the real writer and reports exactly
 * the samples it accepted, so the audio-health detector sees the same audio
 * the backend does without a copy or a second buffer.
 */
private class LevelTapWriter(
    private val delegate: LegPcmWriter,
    private val onWritten: (ShortArray, Int, Int) -> Unit,
) : LegPcmWriter {
    override fun write(samples: ShortArray, offset: Int, count: Int): Int {
        val written = delegate.write(samples, offset, count)
        if (written > 0) onWritten(samples, offset, written)
        return written
    }

    override fun closeForGap(gap: GapEvent) = delegate.closeForGap(gap)

    override fun closeForCallEnd() = delegate.closeForCallEnd()
}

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

/**
 * #834 RTF summary persisted in [TranscriptMeta.rtfSummary] (TEXT column, no
 * schema change). One line, leg sections then the combined metric:
 *
 * ```
 * near:n=42 audio=12.000 wall=4.200 rtf=0.350 p50=0.340 p95=0.720 max=0.980; far:n=38 audio=11.400 wall=5.928 rtf=0.520 p50=0.500 p95=0.800 max=1.100; combined=0.870
 * ```
 *
 * Grammar: `section ("; " section)* ["; combined=" FIXED]`, where a section is
 * `("near"|"far") ":n=" INT " audio=" FIXED " wall=" FIXED " rtf=" FIXED
 * " p50=" FIXED " p95=" FIXED " max=" FIXED`. A leg section exists only when
 * that leg ran at least one analysis pass; combined exists only when both legs
 * did (DESIGN-B 6.3: near + far headroom).
 *
 * Semantics (all wall/audio, RTF > 1 = slower than real time - the keep-up
 * convention; DESIGN-B 6.2's "audio/wall" formula text only makes its 0.7/1.0
 * thresholds meaningful inverted):
 * - `n` analysis passes, `audio`/`wall` their summed seconds (so `rtf` is
 *   verifiable as wall/audio);
 * - `rtf` the call aggregate sum(wall)/sum(audio);
 * - `p50`/`p95` per-pass RTF percentile estimates (histogram, 0.02-wide
 *   buckets, error <= 0.01, clamped to `max`);
 * - `max` the exact worst pass.
 *
 * Consumers: the Recents sheet prints the string verbatim after "RTF "; the
 * acceptance scorer (wer_kit.parse_rtf_summary) reads the p50/p95/max
 * triplets per near/far section and ignores the extra keys. Returns null when
 * nothing was measured - never a zero or an estimate.
 */
internal fun formatRtfSummary(snapshot: RtfSnapshot?): String? {
    if (snapshot == null) return null
    val near = rtfSection("near", snapshot.near)
    val far = rtfSection("far", snapshot.far)
    if (near == null && far == null) return null
    val sections = ArrayList<String>(3)
    near?.let(sections::add)
    far?.let(sections::add)
    // Only two emitted leg sections make the headroom metric meaningful: a
    // leg object with zero passes is not a measurement.
    if (near != null && far != null) {
        snapshot.combined?.takeIf { it.isFinite() }?.let { sections.add("combined=${fixed(it)}") }
    }
    return sections.joinToString("; ")
}

/** One leg's section of [formatRtfSummary]; null when the leg measured nothing. */
private fun rtfSection(name: String, leg: LegRtfSnapshot?): String? {
    if (leg == null || leg.passes <= 0L) return null
    val values = listOf(leg.audioSec, leg.wallSec, leg.rtf, leg.p50, leg.p95, leg.max)
    if (values.any { !it.isFinite() }) return null
    return "$name:n=${leg.passes} audio=${fixed(leg.audioSec)} wall=${fixed(leg.wallSec)} " +
        "rtf=${fixed(leg.rtf)} p50=${fixed(leg.p50)} p95=${fixed(leg.p95)} max=${fixed(leg.max)}"
}

/** Fixed 3-decimal form, locale-independent (comma decimals would break parsers). */
private fun fixed(value: Double): String = String.format(Locale.ROOT, "%.3f", value)

