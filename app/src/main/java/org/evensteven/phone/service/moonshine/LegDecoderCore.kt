package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.LegRtfSnapshot
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection

/**
 * One leg of the Moonshine caption backend (#834, DESIGN-B 5-7): the bounded
 * input queue, the drain-time energy gate, the keep-up detector with its
 * pause/probe-resume/anti-flap state machine, the partial coalescer and the
 * decoder-driven utterance tracking.
 *
 * Threading: [pushPcm] runs on the caption drain thread (never the audio
 * thread: copy + enqueue only); [step], [requestStop] bookkeeping and
 * [finishOnDecoderThread] run on this leg's decoder thread. The decoder seam
 * is only touched from [step]/[finishOnDecoderThread], so all native stream
 * calls stay on the decoder thread.
 *
 * Gap ownership: seam discontinuities (ring overflow, hold/pause skips, mute
 * spans) are already reported as `[gap]` markers by the coordinator's queue
 * drain (INTEGRATION.md 1), so this core only RESETS silently for them and
 * emits a `[gap]` for discontinuities it detects itself (keep-up pauses and
 * decoder errors) - exactly one marker per discontinuity either way.
 */
class LegDecoderCore(
    val direction: PcmTapDirection,
    private val sink: CaptionSink,
    private val decoder: MoonshineDecoder,
    private val config: MoonshineConfig = MoonshineConfig(),
    private val nowMs: () -> Long,
) {

    enum class PauseState { RUNNING, PAUSED, RESUMING }

    private val queue = ChunkQueue(
        config.queueCapacityChunks,
        isSpeech = { EnergyGate.rmsDbfs(it) > config.gateCloseDbfs },
    )
    private val gate = EnergyGate(config)
    private val detector = KeepUpDetector(config, nowMs)

    // ---- assembly (drain thread only) ----
    private val assembly = ShortArray(config.chunkSamples)
    private var assemblyCount = 0
    private var assemblyCapturedAtMs = 0L
    private var assemblyGeneration = 0L

    // ---- decoder-thread state ----
    private var streamHandle: Int? = null
    private var streamFailed = false
    private var overflowBaselineSet = false
    @Volatile private var started = false
    private var stopping = false
    private var stopDeadlineMs = Long.MAX_VALUE
    // Volatile: markAbandoned() reads both from the stopping thread.
    @Volatile private var currentGeneration = Long.MIN_VALUE
    @Volatile private var currentCapturedAtMs = 0L
    private var lastCapturedAtMs = -1L
    private var lastChunkSamples = 0
    private var pendingAudioSec = 0.0

    @Volatile private var pauseState = PauseState.RUNNING
        set(value) {
            // RESUMING decodes again, so only PAUSED means "no captions".
            val was = field == PauseState.PAUSED
            field = value
            val now = value == PauseState.PAUSED
            if (was != now) sink.onKeepUpPause(direction, now)
        }
    private val probeBuffer = ArrayList<ShortArray>()
    private var lastProbeAtMs = 0L
    private var goodProbeStreak = 0
    private var resumeViolatedSinceMs: Long? = null
    private var captionsAtResume = 0L
    private var suppressEvents = false
    private var antiFlapLocked = false

    /**
     * Startup backlog still to decode after a slow model load. While > 0 the
     * keep-up pause trigger is skipped: retained pre-roll audio is decoded in
     * order first; the RTF detector governs pausing only after it is drained.
     */
    private var startupBacklog = 0

    /**
     * True from start until the leg has caught up with live audio after the
     * model load. Live audio keeps arriving while the retained pre-roll is
     * decoded, so the larger bound must outlive the load itself: shrinking it
     * at once evicts retained speech and looks like an overload on a phone
     * that is fast enough. Written by the decoder thread, read by the drain
     * thread.
     */
    @Volatile private var catchingUp = true

    /** Overflow events present when the model first became ready (surfaced once). */
    private var startupOverflowEvents = 0L

    /** Speech evictions already accounted for by a gap (or by [overflowGapPending]). */
    private var markedOverflowEvents = 0L

    /**
     * Live audio was evicted from this leg's own queue and no gap says so yet.
     * The seam knows nothing about it. The gap waits for the open line to end,
     * so it follows the words it belongs to.
     */
    private var overflowGapPending = false

    /** Capture time of the last loss marked, and the finals emitted up to it. */
    private var lastLossAtMs = Long.MIN_VALUE
    private var finalsAtLastGap = 0L

    /** True after the first retained chunk was decoded (startup episode over). */
    private var firstChunkDecoded = false

    private class LineState(val lineId: Long, val capturedAtMs: Long) {
        var revision = 0
        var latestText = ""
        var lastEmittedText = ""
        var lastEmitAtMs = Long.MIN_VALUE
    }

    private val openLines = LinkedHashMap<Long, LineState>()

    /** Copy of the open lines for [markAbandoned], which runs on another thread. */
    @Volatile private var openText: List<Pair<CaptionKey, String>> = emptyList()

    // ---- counters (metrics + tests; monotonic) ----
    var chunksFed = 0L; private set
    var chunksGatedOut = 0L; private set
    var chunksDiscarded = 0L; private set
    var streamResets = 0L; private set
    var gapsEmitted = 0L; private set
    var finalsEmitted = 0L; private set
    var partialsEmitted = 0L; private set
    var probesRun = 0L; private set

    init {
        decoder.setEventListener(::onEvent)
    }

    // ------------------------------------------------------------------
    // Producer side (caption drain thread)
    // ------------------------------------------------------------------

    /**
     * Accepts one drained 16 kHz chunk: copies into the 1280-sample assembly
     * buffer and offers whole chunks to the bounded queue. Only a short copy
     * and an enqueue happen here - no decoder call, no blocking.
     */
    fun pushPcm(chunk: PcmChunk) {
        if (!started) return
        if (assemblyCount > 0 && chunk.generation != assemblyGeneration) {
            // Never splice two call generations into one chunk.
            queue.offer(assembly.copyOf(assemblyCount), assemblyCapturedAtMs, assemblyGeneration, offerCapacityChunks())
            assemblyCount = 0
        }
        assemblyGeneration = chunk.generation
        var offset = 0
        while (offset < chunk.samples.size) {
            if (assemblyCount == 0) {
                assemblyCapturedAtMs =
                    chunk.capturedAtMs + offset * 1000L / config.sampleRateHz
            }
            val n = minOf(assembly.size - assemblyCount, chunk.samples.size - offset)
            System.arraycopy(chunk.samples, offset, assembly, assemblyCount, n)
            assemblyCount += n
            offset += n
            if (assemblyCount == assembly.size) {
                queue.offer(assembly.copyOf(), assemblyCapturedAtMs, assemblyGeneration, offerCapacityChunks())
                assemblyCount = 0
            }
        }
    }

    /**
     * Input-queue capacity for the CURRENT phase: while the model is loading
     * and until the leg has caught up, the pre-roll allowance is added on top of
     * the steady capacity so the first seconds of speech survive the load.
     */
    private fun offerCapacityChunks(): Int {
        if (catchingUp) return config.queueCapacityChunks + preRollChunks()
        return config.queueCapacityChunks
    }

    private fun preRollChunks(): Int =
        (config.preRollCapacityMs / config.chunkMs).toInt().coerceAtLeast(0)

    /** Leg input queue occupancy for the debug surface / detector. */
    fun queueOccupancy(): Double = queue.occupancy()

    /** Call-to-date RTF of this leg (see [RtfAccumulator]); null before any pass. */
    fun rtfSnapshot(): LegRtfSnapshot? = detector.rtfSnapshot()

    fun queueSize(): Int = queue.size()

    fun overflowEventCount(): Long = queue.overflowEventCount()

    fun droppedSampleCount(): Long = queue.droppedSampleCount()

    // ------------------------------------------------------------------
    // Decoder thread
    // ------------------------------------------------------------------

    /** Enables the leg; the stream is opened lazily on the decoder thread. */
    fun start() {
        started = true
    }

    fun pauseState(): PauseState = pauseState

    fun isAntiFlapLocked(): Boolean = antiFlapLocked

    /** Marks the leg stopping; queued audio is drained within [MoonshineConfig.stopDrainBoundMs]. */
    fun requestStop() {
        if (stopping) return
        stopping = true
        stopDeadlineMs = nowMs() + config.stopDrainBoundMs
    }

    /** True while the decoder thread should keep stepping (running or bounded stop drain). */
    fun shouldContinue(): Boolean {
        if (!started) return false
        if (!stopping) return true
        // A partial assembly block is left to finishOnDecoderThread: step()
        // cannot consume it, so waiting for it would only use up the bound.
        // Without a stream (model still loading) nothing can be decoded any more.
        return nowMs() < stopDeadlineMs && queue.size() > 0 &&
            (streamHandle != null || decoder.isReady())
    }

    /**
     * One decoder-thread iteration: consumes at most one queued chunk.
     * Returns true when it did work (a chunk was consumed), false when idle.
     *
     * While the model is still loading ([MoonshineDecoder.isReady] false) the
     * queue is left alone: the backlog is retained (bounded pre-roll) instead
     * of being dropped, and nothing is fed to a stream that cannot exist yet.
     */
    fun step(): Boolean {
        if (!started) return false
        val ready = ensureStream()
        if (!ready) {
            if (!streamFailed) return false // loading: keep the backlog
            // Model load failed: keep the queue bounded by discarding.
            catchingUp = false
            val chunk = queue.poll() ?: return false
            chunksDiscarded++
            return true
        }
        if (!overflowBaselineSet) {
            // First ready pass: whatever overflowed during the load pre-roll
            // is real lost audio. Baseline the detector HERE so it starts from
            // the post-load state, and remember the loss to surface it as one
            // [gap] at the head before the retained backlog is decoded.
            overflowBaselineSet = true
            startupOverflowEvents = queue.speechOverflowEventCount()
            markedOverflowEvents = startupOverflowEvents
            startupBacklog = queue.size()
            detector.baselineOverflow(
                totalEvents = queue.overflowEventCount(),
                totalDroppedSamples = queue.droppedSampleCount(),
            )
        }
        if (catchingUp && queue.occupancy() < config.occupancyClear) catchingUp = false
        val chunk = queue.poll() ?: return false
        noteOverflow()
        currentCapturedAtMs = chunk.capturedAtMs
        onGenerationBoundary(chunk)
        if (!firstChunkDecoded) {
            firstChunkDecoded = true
            if (startupOverflowEvents > 0) emitGap("startup_overflow")
            lastCapturedAtMs = chunk.capturedAtMs
            lastChunkSamples = chunk.pcm.size
        } else {
            detectSeamDiscontinuity(chunk)
        }
        detector.onOverflowSnapshot(
            totalEvents = queue.overflowEventCount(),
            totalDroppedSamples = queue.droppedSampleCount(),
            sampleRateHz = config.sampleRateHz,
        )
        detector.onOccupancy(queue.occupancy())
        // The loss ended the line (or none was open): mark it before this chunk
        // can start the next one. Not if this chunk is about to pause the leg:
        // the keep_up gap then stands for both.
        val aboutToPause = !stopping && startupBacklog == 0 && detector.overflowTriggered()
        if (openLines.isEmpty() && !aboutToPause) emitPendingOverflowGap()
        if (stopping) {
            // Bounded tail: a leg that shows captions (RUNNING or RESUMING)
            // decodes it, a paused leg discards it under its pause gap.
            if (pauseState == PauseState.PAUSED) chunksDiscarded++
            else decode(chunk)
            if (startupBacklog > 0) startupBacklog--
            return true
        }
        when (pauseState) {
            PauseState.PAUSED -> pausedChunk(chunk)
            PauseState.RUNNING, PauseState.RESUMING -> decode(chunk)
        }
        // Decremented after decode so the last backlog chunk is still treated
        // as startup draining and cannot trigger a keep-up pause by itself.
        if (startupBacklog > 0) startupBacklog--
        if (openLines.isEmpty()) emitPendingOverflowGap()
        return true
    }

    /** A paused leg's keep_up gap already covers what its queue drops. */
    private fun noteOverflow() {
        val events = queue.speechOverflowEventCount()
        if (events > markedOverflowEvents && pauseState != PauseState.PAUSED) overflowGapPending = true
        markedOverflowEvents = events
    }

    private fun emitPendingOverflowGap() {
        if (!overflowGapPending) return
        // A slow phone can evict on every step. While no words came since the
        // last gap that is one lost stretch, so one gap.
        val sameStretch = gapsEmitted > 0 && finalsEmitted == finalsAtLastGap &&
            currentCapturedAtMs - lastLossAtMs <= OVERFLOW_GAP_MERGE_MS
        if (sameStretch) {
            overflowGapPending = false
            lastLossAtMs = currentCapturedAtMs
        } else {
            emitGap("overflow")
        }
    }

    /**
     * Final decoder-thread actions: let the library complete its open lines,
     * flush whatever is left as finals, then stop and free the stream.
     */
    fun finishOnDecoderThread() {
        val handle = streamHandle
        val lostSpeech = !streamFailed && dropUndecodedTail()
        // Flush the trailing partial assembly block (if any) before closing:
        // it is real audio and would otherwise be dropped without a marker.
        if (handle != null && assemblyCount > 0) {
            val tail = assembly.copyOf(assemblyCount)
            assemblyCount = 0
            if (gate.isOpen(tail)) {
                runCatching { decoder.addAudio(handle, tail, config.sampleRateHz) }
            }
        }
        if (handle != null) {
            runCatching { decoder.stopStream(handle) }
        }
        flushFinals()
        if (lostSpeech) emitGap("stop_truncated") else emitPendingOverflowGap()
        if (handle != null) {
            runCatching { decoder.freeStream(handle) }
        }
        streamHandle = null
        started = false
    }

    /**
     * Drops what the bounded stop drain left undecoded. Returns true when that
     * was speech the user has not been told about: a paused leg already has its
     * gap, and silence is no loss.
     */
    private fun dropUndecodedTail(): Boolean {
        var speech = false
        var dropped = false
        while (true) {
            val chunk = queue.poll() ?: break
            dropped = true
            chunksDiscarded++
            if (gate.isOpen(chunk.pcm)) speech = true
            // Hung up before the first decoded block: the gap needs a call generation.
            if (currentGeneration == Long.MIN_VALUE) currentGeneration = chunk.generation
        }
        // Never splice the newest block onto audio from before the loss.
        if (dropped && assemblyCount > 0) {
            if (gate.isOpen(assembly.copyOf(assemblyCount))) speech = true
            assemblyCount = 0
        }
        return speech && pauseState != PauseState.PAUSED
    }

    /**
     * The backend gave up waiting for this leg's decoder thread, which is stuck
     * in a native pass. Called from the stopping thread before the store
     * closes, because the leg's own final flush will come too late: saves the
     * text of the open lines as it was, then the gap. A paused leg already has
     * its gap.
     */
    fun markAbandoned() {
        if (currentGeneration == Long.MIN_VALUE || pauseState == PauseState.PAUSED) return
        for ((key, text) in openText) sink.onFinal(key, text)
        sink.onGap(
            CaptionKey(
                callGeneration = currentGeneration,
                direction = direction,
                engineUtteranceId = 0L,
                revision = 0,
                capturedAtMs = currentCapturedAtMs,
            ),
            "stop_truncated",
        )
    }

    // ------------------------------------------------------------------
    // Decode path
    // ------------------------------------------------------------------

    private fun ensureStream(): Boolean {
        if (streamHandle != null) return true
        if (streamFailed) return false
        // Slow model load: never block the decoder thread on it and never
        // open a stream before the model exists. The queue keeps the pre-roll.
        if (!decoder.isReady()) return false
        return try {
            val handle = decoder.createStream()
            decoder.startStream(handle)
            streamHandle = handle
            true
        } catch (_: Throwable) {
            streamFailed = true
            false
        }
    }

    private fun decode(chunk: ChunkQueue.Chunk) {
        if (!gate.isOpen(chunk.pcm)) {
            chunksGatedOut++
            resumeViolatedSinceMs = null // silence: the violation is not unbroken
            return
        }
        val audioSec = chunk.pcm.size.toDouble() / config.sampleRateHz
        pendingAudioSec += audioSec
        val handle = streamHandle ?: return
        val t0 = nowMs()
        runCatching { decoder.addAudio(handle, chunk.pcm, config.sampleRateHz) }
        val wallMs = nowMs() - t0
        chunksFed++
        if (wallMs >= config.analysisMinWallMs) {
            detector.onPass(audioSec = pendingAudioSec, wallSec = wallMs / 1000.0)
            pendingAudioSec = 0.0
        }
        detector.onOccupancy(queue.occupancy())
        if (stopping) {
            // Nothing new arrives: pausing now would only lose the last words.
        } else if (startupBacklog > 0) {
            // Draining retained pre-roll: never pause on the backlog itself.
            // The RTF detector governs pausing after it is drained.
        } else if (detector.shouldTrigger()) {
            enterPause()
        } else if (pauseState == PauseState.RESUMING) {
            if (detector.shouldClear()) {
                pauseState = PauseState.RUNNING
                detector.noteResumed()
            } else if (resumeViolated()) {
                // Clear violation: drop back to PAUSED without counting as a
                // detection (the backlog is discarded). A new gap only if this
                // resume showed captions: otherwise the first gap still covers it.
                flushFinals()
                if (partialsEmitted + finalsEmitted > captionsAtResume) emitGap("keep_up")
                overflowGapPending = false // same lost stretch
                resetStream()
                pauseState = PauseState.PAUSED
                lastProbeAtMs = nowMs()
                probeBuffer.clear()
                goodProbeStreak = 0
            }
        }
    }

    // ------------------------------------------------------------------
    // Pause / probe state machine (DESIGN-B 6.3)
    // ------------------------------------------------------------------

    /** True once the clear conditions stayed violated for [MoonshineConfig.resumeViolationMs]. */
    private fun resumeViolated(): Boolean {
        if (detector.clearConditionsMet()) {
            resumeViolatedSinceMs = null
            return false
        }
        val now = nowMs()
        val since = resumeViolatedSinceMs ?: now.also { resumeViolatedSinceMs = it }
        return now - since >= config.resumeViolationMs
    }

    private fun enterPause() {
        // Words first, then the gap: the other way round the transcript shows the
        // loss before the last words and nothing where the captions really stop.
        flushFinals()
        emitGap("keep_up")
        catchingUp = false
        queue.clear()
        resetStream()
        pauseState = PauseState.PAUSED
        lastProbeAtMs = nowMs()
        probeBuffer.clear()
        goodProbeStreak = 0
        if (detector.noteDetection()) antiFlapLocked = true
    }

    private fun pausedChunk(chunk: ChunkQueue.Chunk) {
        if (antiFlapLocked) {
            chunksDiscarded++
            return
        }
        val now = nowMs()
        if (now - lastProbeAtMs >= config.probeIntervalMs && probeBuffer.size < config.probeChunks) {
            probeBuffer.add(chunk.pcm)
            if (probeBuffer.size == config.probeChunks) runProbe()
        } else {
            chunksDiscarded++
        }
    }

    /**
     * Decodes a 0.5 s probe from fresh audio, measures its RTF, resets the
     * stream (probe captions are suppressed) and updates the resume streak.
     */
    private fun runProbe() {
        val handle = streamHandle ?: run { probeBuffer.clear(); return }
        suppressEvents = true
        var audioSec = 0.0
        var wallSec = 0.0
        var pending = 0.0
        try {
            for (pcm in probeBuffer) {
                if (!gate.isOpen(pcm)) continue
                pending += pcm.size.toDouble() / config.sampleRateHz
                val t0 = nowMs()
                runCatching { decoder.addAudio(handle, pcm, config.sampleRateHz) }
                val wall = nowMs() - t0
                if (wall >= config.analysisMinWallMs) {
                    audioSec += pending
                    wallSec += wall / 1000.0
                    pending = 0.0
                }
            }
        } finally {
            suppressEvents = false
            probeBuffer.clear()
        }
        resetStream()
        probesRun++
        lastProbeAtMs = nowMs()
        // Silence (or too little speech for one analysis pass) measured
        // nothing: it is no evidence that the phone is slow, so keep the streak.
        if (audioSec <= 0.0) return
        val rtf = wallSec / audioSec
        if (rtf < config.probeRtfResume) goodProbeStreak++ else goodProbeStreak = 0
        if (goodProbeStreak >= config.probeGoodStreak && detector.overflowQuiet()) {
            pauseState = PauseState.RESUMING
            resumeViolatedSinceMs = null
            captionsAtResume = partialsEmitted + finalsEmitted
            detector.noteResumed()
        }
    }

    // ------------------------------------------------------------------
    // Gap / reset
    // ------------------------------------------------------------------

    private fun onGenerationBoundary(chunk: ChunkQueue.Chunk) {
        if (currentGeneration == Long.MIN_VALUE) {
            currentGeneration = chunk.generation
            return
        }
        if (chunk.generation == currentGeneration) return
        // Hold/resume/rebind/call-end boundary: the seam owns the [gap].
        // Flush under the OLD generation so the final keeps its own key.
        flushFinals()
        resetStream()
        currentGeneration = chunk.generation
        lastCapturedAtMs = -1L
        lastChunkSamples = 0
        // The store may have dropped the last gap as stale: never merge into it.
        finalsAtLastGap = -1L
        // Still paused: the store drops a gap of an older generation, so the
        // first one may be missing. Say it again for this part of the call.
        if (pauseState == PauseState.PAUSED) emitGap("keep_up")
    }

    /**
     * Capture-time jump detection: the seam's timestamps are taken at enqueue,
     * so a jump larger than the previous chunk's own audio duration means the
     * seam dropped or skipped audio (overflow, pause, mute span). The seam
     * already emitted the marker; the decoder only has to reset.
     */
    private fun detectSeamDiscontinuity(chunk: ChunkQueue.Chunk) {
        if (lastCapturedAtMs >= 0L) {
            val expected = lastCapturedAtMs + lastChunkSamples * 1000L / config.sampleRateHz
            if (chunk.capturedAtMs - expected > config.discontinuityMs) {
                flushFinals()
                resetStream()
            }
        }
        lastCapturedAtMs = chunk.capturedAtMs
        lastChunkSamples = chunk.pcm.size
    }

    private fun resetStream() {
        val handle = streamHandle ?: return
        runCatching { decoder.startStream(handle) }
        streamResets++
        openLines.clear()
        openText = emptyList()
        gate.reset()
        resumeViolatedSinceMs = null
    }

    private fun emitGap(category: String) {
        gapsEmitted++
        overflowGapPending = false // any gap here covers it
        lastLossAtMs = currentCapturedAtMs
        finalsAtLastGap = finalsEmitted
        sink.onGap(
            CaptionKey(
                callGeneration = currentGeneration,
                direction = direction,
                engineUtteranceId = openLines.keys.lastOrNull() ?: 0L,
                revision = 0,
                capturedAtMs = currentCapturedAtMs,
            ),
            category,
        )
    }

    // ------------------------------------------------------------------
    // Line events -> keyed captions (partial coalescing, finals)
    // ------------------------------------------------------------------

    private fun onEvent(event: MoonshineEvent) {
        if (suppressEvents) return
        when (event) {
            is MoonshineEvent.LineStarted -> {
                val state = LineState(event.lineId, currentCapturedAtMs)
                state.latestText = event.text
                openLines[event.lineId] = state
                maybeEmitPartial(state, event.text)
            }
            is MoonshineEvent.LineTextChanged -> {
                val state = openLines[event.lineId]
                    ?: LineState(event.lineId, currentCapturedAtMs).also { openLines[event.lineId] = it }
                state.latestText = event.text
                maybeEmitPartial(state, event.text)
            }
            is MoonshineEvent.LineCompleted -> {
                val state = openLines.remove(event.lineId)
                    ?: LineState(event.lineId, currentCapturedAtMs)
                state.latestText = event.text
                emitFinal(state, event.text)
            }
            is MoonshineEvent.Error -> {
                flushFinals()
                emitGap("engine_error")
                resetStream()
            }
        }
        openText = openLines.values.filter { it.latestText.isNotBlank() }
            .map { key(it, it.revision) to it.latestText }
    }

    private fun maybeEmitPartial(state: LineState, text: String) {
        if (text.isBlank() || text == state.lastEmittedText) return
        if (pauseState == PauseState.PAUSED) return
        if (queue.occupancy() > config.partialSuppressOccupancy) return
        val now = nowMs()
        if (state.lastEmitAtMs != Long.MIN_VALUE &&
            now - state.lastEmitAtMs < config.partialMinIntervalMs
        ) {
            return
        }
        state.lastEmitAtMs = now
        state.lastEmittedText = text
        partialsEmitted++
        sink.onPartial(key(state, state.revision++), text)
    }

    private fun emitFinal(state: LineState, text: String) {
        if (text.isBlank()) return
        finalsEmitted++
        sink.onFinal(key(state, state.revision), text)
    }

    /** Flushes every open line as a final with its latest text. */
    private fun flushFinals() {
        for (state in openLines.values.toList()) {
            emitFinal(state, state.latestText)
        }
        openLines.clear()
        openText = emptyList()
    }

    private fun key(state: LineState, revision: Int): CaptionKey = CaptionKey(
        callGeneration = currentGeneration,
        direction = direction,
        engineUtteranceId = state.lineId,
        revision = revision,
        capturedAtMs = state.capturedAtMs,
    )

    private companion object {
        /** Evictions closer than this with no words between them are one lost stretch. */
        const val OVERFLOW_GAP_MERGE_MS = 5_000L
    }
}
