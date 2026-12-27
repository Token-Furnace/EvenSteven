package org.evensteven.phone.sip

/**
 * Transcription backend selection and single-active-backend binding (#834).
 *
 * Selection is EXPLICIT when [requested] is set (the settings choice): only
 * that backend is considered and its unavailability is reported, never worked
 * around. With [requested] == null (AUTO) the product order applies -
 * [TranscriptionBackendId.MLKIT_ADVANCED] -> [TranscriptionBackendId.MLKIT_BASIC]
 * -> [TranscriptionBackendId.NEMOTRON] (the only one the app binds, #1299)
 * -> [TranscriptionBackendId.MOONSHINE] - followed by the legacy spike order
 * ([TranscriptionBackendId.LITERT] -> [TranscriptionBackendId.ORT_QNN] ->
 * [TranscriptionBackendId.WHISPER_CPP]); the spike chain is not v1 product
 * behavior, it only keeps the spike stubs working.
 *
 * AUTO never binds a backend that is not provably available: a backend whose
 * asynchronous probe is still running reports [BackendAvailability.pending] and
 * is DEFERRED, not selected. While nothing is bound the engine keeps incoming
 * chunks in a bounded FIFO (the pre-start allowance) instead of dropping them;
 * when a deferred backend becomes available ([onBackendAvailabilityChanged] ->
 * [retryPending]) it is started and the retained audio is delivered in arrival
 * order. If the bound backend later reports unavailable, AUTO falls back to the
 * next candidate; a manual choice is fenced and reported, never silently
 * switched.
 *
 * Every backend skipped for unavailability is reported through
 * [TranscriptionListener.onUnavailable] with its typed reason before the next
 * candidate is tried; when none is available the listener receives
 * [UnavailableReason.AllBackends] and the engine stays inert.
 *
 * The engine never throws: backend or listener failures are contained (a
 * crashing backend counts as unavailable and the chain continues). Starting is
 * the caller's gated decision (captions enabled); this class assumes the caller
 * enables transcription before calling [start].
 */
class TranscriptionEngine(
    private val backends: List<Transcriber>,
    private val listener: TranscriptionListener,
    /**
     * Explicit backend requested by the settings choice; null means AUTO.
     * A requested backend that is not in [backends] is reported unavailable,
     * never silently replaced.
     */
    private val requested: TranscriptionBackendId? = null,
    /**
     * Bounded pre-start allowance: samples kept (both legs together) while no
     * backend is bound yet. 20 s at 16 kHz covers a cold Moonshine load on a
     * slower phone; older audio beyond it is evicted and reported as a
     * `startup_overflow` gap, never dropped silently.
     */
    private val preStartCapacitySamples: Int = DEFAULT_PRE_START_CAPACITY_SAMPLES,
) {

    private val lock = Any()

    private var active: Transcriber? = null

    /** Candidate reserved by a selection pass while its start() runs (reentrancy fence). */
    private var binding: Transcriber? = null

    /** True after [stop] until the next [start]: pushes are dropped, never re-buffered. */
    private var stopped = false

    /** Chunks retained while no backend is bound (arrival order, guarded by [lock]). */
    private val preStartBuffer = ArrayDeque<PcmChunk>()
    private var preStartSamples = 0L

    /** Sides switched off with [setDecoding]; kept for a backend that binds later. */
    private val decodingOff = HashSet<PcmTapDirection>()

    /** Evicted pre-start samples per direction, reported as a gap when flushing. */
    private val preStartDropped = LinkedHashMap<PcmTapDirection, Long>()

    /**
     * True while a bound backend is being fed its retained pre-roll: pushes keep
     * buffering so the retained audio can never overtake newer audio.
     */
    private var flushing = false

    /** Backends whose unavailability was already reported (no duplicate log lines). */
    private val reported = HashSet<TranscriptionBackendId>()

    /** AUTO candidates excluded after a late unavailability (fallback). */
    private val excluded = HashSet<TranscriptionBackendId>()

    /** Candidates whose async probe has not answered yet (pending verdict). */
    private val deferredIds = HashSet<TranscriptionBackendId>()

    /** True once every candidate is exhausted; new frames are dropped/counted. */
    private var exhausted = false

    private var droppedBeforeStart = 0L

    /** Rate limit for the idle-drain retry (not the probe-callback retry). */
    private var lastRetryAtMs = 0L

    /**
     * Backends that ran [Transcriber.prepare] (they may hold real resources,
     * e.g. a loaded model) but were never started. [stop] releases them too,
     * so a call that ends between ringing and connect does not leak.
     * Concurrent: prepare runs on a background dispatcher, stop on the call
     * thread.
     */
    private val prepared: MutableSet<Transcriber> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Backends stopped because their load finished after [stop]. They must not
     * be bound by a later [start] and must not be stopped again by [stop].
     */
    private val deadAfterPrepare: MutableSet<Transcriber> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Backends that proved unavailable after being bound; stopped at call end,
     * never synchronously from the drain thread that reported them.
     */
    private val retired = HashSet<Transcriber>()

    /** The bound backend, if any. */
    fun activeBackend(): Transcriber? = synchronized(lock) { active }

    /** Start the requested backend, or the first provably available AUTO candidate. */
    fun start() {
        val decision: Decision
        synchronized(lock) {
            stopped = false
            if (active != null || binding != null) return
            decision = decideLocked(probe = true)
        }
        applyDecision(decision)
    }

    /**
     * Retries deferred AUTO candidates using only cached, non-blocking verdicts
     * ([Transcriber.peekAvailability]) - safe on a drain thread. Call it from
     * the drain loop or on [onBackendAvailabilityChanged]. Returns true when a
     * backend was bound by this retry.
     *
     * Rate-limited (unless [force], the probe-callback path): a retry can touch
     * backends' cached checks, so idle drains do not pay it every poll. While a
     * backend is bound it re-checks that backend's cached verdict, so a lost
     * unavailability callback cannot leave a dead backend active forever.
     */
    fun retryPending(force: Boolean = false): Boolean {
        if (!force) {
            synchronized(lock) {
                val now = System.currentTimeMillis()
                if (now - lastRetryAtMs < RETRY_MIN_INTERVAL_MS) return false
                lastRetryAtMs = now
            }
        }
        var decision: Decision? = null
        synchronized(lock) {
            if (binding != null) return false
            val bound = active
            if (bound != null) {
                if (requested != null) return false
                val peek = if (bound.availabilityPeekSupported) bound.peekAvailability() else null
                if (peek == null || peek.available || peek.pending) return false
                // Late unavailability without a callback: retire and fall back.
                retired.add(bound)
                active = null
                excluded.add(bound.id)
                val next = decideLocked(probe = false)
                decision = Decision(
                    bound = next.bound,
                    reports = listOf(UnavailableReason.Backend(bound.id, loudReason(bound, peek))) + next.reports,
                    allBackends = next.allBackends,
                    finalLoss = next.finalLoss,
                )
            } else {
                if (exhausted) return false
                if (requested != null) {
                    // A deferred MANUAL choice resolves only when its cached
                    // verdict exists; then decideLocked reports it honestly
                    // (available binds, unavailable goes inert with AllBackends).
                    val target = backends.firstOrNull { it.id == requested }
                    if (target == null || target.peekAvailability() == null) return false
                }
                decision = decideLocked(probe = false)
            }
        }
        val decided = decision ?: return false
        applyDecision(decided)
        return decided.bound != null
    }

    /**
     * An asynchronous availability probe answered for [backend] (#834): retry
     * deferred AUTO candidates now. Called from the listener callback path.
     */
    fun onBackendAvailabilityChanged(backend: TranscriptionBackendId) {
        retryPending(force = true)
    }

    /**
     * The BOUND backend turned out unavailable after all (its asynchronous
     * verdict changed). In AUTO the engine retires it and retries the next
     * candidate; a manual choice is never silently switched - it is fenced
     * (stopped, no further audio forwarded) and the terminal state is reported.
     */
    fun onBackendUnavailable(reason: UnavailableReason) {
        val backend = (reason as? UnavailableReason.Backend)?.backend ?: return
        var decision: Decision? = null
        synchronized(lock) {
            val bound = active ?: return
            if (bound.id != backend) return
            retired.add(bound)
            active = null
            if (requested != null) {
                // Manual stays honest: no fallback, but no dead backend kept
                // receiving audio either.
                exhausted = true
                decision = Decision(
                    bound = null,
                    reports = listOf(reason),
                    allBackends = true,
                    finalLoss = finalLossLocked(),
                )
                preStartBuffer.clear()
                preStartSamples = 0L
                preStartDropped.clear()
            } else {
                excluded.add(backend)
                val next = decideLocked(probe = false)
                decision = Decision(
                    bound = next.bound,
                    reports = listOf(reason) + next.reports,
                    allBackends = next.allBackends,
                    finalLoss = next.finalLoss,
                )
            }
        }
        decision?.let { applyDecision(it) }
    }

    /**
     * Readiness pass over the candidate backends (model files, native load)
     * without binding or delivering audio. Used by the coordinator at call
     * ringing: the Moonshine model takes seconds to load, far too long to pay
     * mid-speech. Never throws; each verdict is returned in candidate order.
     */
    fun prepare(): List<BackendAvailability> =
        backends.map { candidate ->
            val verdict = runCatching { candidate.prepare() }.getOrElse { err ->
                BackendAvailability(
                    candidate.id,
                    false,
                    "prepare crashed category=" + err.javaClass.simpleName,
                )
            }
            // The call ended during the load: [stop] has already run and did not
            // see this backend. It sets [stopped] before it reads [prepared], so
            // one of the two always releases the model. Remove and mark the
            // candidate under the same lock that start()/decideLocked() use so a
            // later start cannot bind a backend that is being stopped here.
            val stopNow = synchronized(lock) {
                val shouldStop = stopped
                if (shouldStop) {
                    prepared.remove(candidate)
                    val canStop = candidate !== active && candidate !== binding
                    if (canStop) deadAfterPrepare.add(candidate)
                    canStop
                } else {
                    // A fresh successful prepare makes this candidate usable again.
                    deadAfterPrepare.remove(candidate)
                    prepared.add(candidate)
                    false
                }
            }
            if (stopNow) safe { candidate.stop() }
            verdict
        }

    /** Stop the active backend; safe and idempotent when nothing is active. */
    fun stop() {
        val current: Transcriber?
        val toStop: List<Transcriber>
        val preparedToStop: List<Transcriber>
        val retained: Map<PcmTapDirection, Long>
        val gapBackend: TranscriptionBackendId?
        synchronized(lock) {
            current = active
            active = null
            binding = null
            stopped = true
            retained = finalLossLocked()
            gapBackend = current?.id ?: backends.firstOrNull()?.id
            toStop = retired.toList()
            retired.clear()
            preStartBuffer.clear()
            preStartSamples = 0L
            preStartDropped.clear()
            flushing = false
            exhausted = false
            excluded.clear()
            deferredIds.clear()
            reported.clear()
            preparedToStop = prepared.filter { it !in deadAfterPrepare }.toList()
            prepared.clear()
        }
        // Audio kept for a backend that never decoded it is surfaced, never
        // silently discarded: one gap per direction with the real span.
        if (gapBackend != null) {
            retained.forEach { (direction, samples) ->
                if (samples > 0L) safe { listener.onGap(gapBackend, direction, GAP_CALL_ENDED) }
            }
        }
        (listOfNotNull(current) + toStop).forEach { safe { it.stop() } }
        // Release backends that were prepared but never started (idempotent
        // stop is part of the Transcriber contract).
        for (candidate in preparedToStop) safe { candidate.stop() }
    }

    /**
     * Forward one drained 16 kHz chunk to the active backend. While no backend
     * is bound yet the chunk is RETAINED in the bounded pre-start buffer; only
     * after that buffer overflowed (or every candidate is exhausted) is a chunk
     * dropped, and the drop is counted.
     */
    fun pushPcm(chunk: PcmChunk) {
        val target: Transcriber
        synchronized(lock) {
            if (chunk.direction in decodingOff) return
            val current = active
            val buffering = current == null || flushing
            if (buffering && !stopped && !exhausted) {
                bufferLocked(chunk)
                return
            }
            if (current == null) {
                droppedBeforeStart++
                return
            }
            target = current
        }
        safe { target.pushPcm(chunk) }
    }

    /**
     * Stops or starts decoding one side, any time in the call and from any
     * thread. While off its pushed audio is neither kept nor counted as lost.
     */
    fun setDecoding(direction: PcmTapDirection, on: Boolean) {
        synchronized(lock) {
            if (on) {
                decodingOff.remove(direction)
            } else {
                decodingOff.add(direction)
                preStartSamples -= preStartBuffer.filter { it.direction == direction }.sumOf { it.samples.size }
                preStartBuffer.removeAll { it.direction == direction }
                preStartDropped.remove(direction)
            }
            // Under the lock, so two quick switches reach the backend in order.
            // A backend that is just starting was told the state from before this.
            (active ?: binding)?.let { backend -> safe { backend.setDecoding(direction, on) } }
        }
    }

    /**
     * Pull-mode writer for one leg of the active backend, or null when the
     * active backend is push-style (or nothing is active).
     */
    fun legWriter(callKey: String, direction: PcmTapDirection): LegPcmWriter? {
        val current = synchronized(lock) { active } as? PullTranscriber ?: return null
        return runCatching { current.legWriter(callKey, direction) }.getOrNull()
    }

    /** Bookkeeping counter of chunks dropped after the pre-start allowance overflowed. */
    fun droppedBeforeStartCount(): Long = synchronized(lock) { droppedBeforeStart }

    /** Chunks currently retained for a not-yet-bound backend (tests/debug). */
    fun retainedBeforeStartCount(): Int = synchronized(lock) { preStartBuffer.size }

    // ------------------------------------------------------------------
    // Selection
    // ------------------------------------------------------------------

    private class Decision(
        val bound: Transcriber?,
        val reports: List<UnavailableReason>,
        val allBackends: Boolean,
        val finalLoss: Map<PcmTapDirection, Long>,
    )

    /**
     * One selection pass. [probe] true allows the full (possibly expensive)
     * [Transcriber.isAvailable] - it runs at start on the call thread, where a
     * main-thread backend answers "pending" instead of blocking. [probe] false
     * is the drain-thread retry: only [Transcriber.peekAvailability] is used,
     * never a blocking probe (K12).
     */
    private fun decideLocked(probe: Boolean): Decision {
        val reports = ArrayList<UnavailableReason>()
        var pendingSeen = false
        for (candidate in orderedCandidates()) {
            if (candidate.id in excluded) continue
            if (candidate in deadAfterPrepare) continue
            val verdict = availabilityForLocked(candidate, probe) ?: continue
            if (verdict.pending) {
                pendingSeen = true
                deferredIds.add(candidate.id)
                continue
            }
            deferredIds.remove(candidate.id)
            if (!verdict.available) {
                if (reported.add(candidate.id)) {
                    reports.add(UnavailableReason.Backend(candidate.id, loudReason(candidate, verdict)))
                }
                continue
            }
            // Reserve before start(): a backend's start() that re-enters the
            // engine must see the reservation and never double-bind.
            binding = candidate
            for (direction in PcmTapDirection.entries) {
                safe { candidate.setDecoding(direction, direction !in decodingOff) }
            }
            val startError = runCatching { candidate.start(); null as Throwable? }.getOrElse { it }
            binding = null
            if (startError != null) {
                if (reported.add(candidate.id)) {
                    reports.add(
                        UnavailableReason.Backend(
                            candidate.id,
                            "start crashed category=" + startError.javaClass.simpleName,
                        )
                    )
                }
                continue
            }
            active = candidate
            return Decision(candidate, reports, allBackends = false, finalLoss = emptyMap())
        }
        // Nothing bound: if a deferred candidate may still resolve, wait (the
        // probe callback calls retryPending). Only a fully exhausted chain is
        // reported and its retained audio surfaced as final gaps.
        if (pendingSeen || (!probe && hasUnresolvedDeferred())) {
            return Decision(null, reports, allBackends = false, finalLoss = emptyMap())
        }
        exhausted = true
        val loss = finalLossLocked()
        preStartBuffer.clear()
        preStartSamples = 0L
        preStartDropped.clear()
        return Decision(null, reports, allBackends = true, finalLoss = loss)
    }

    /**
     * Verdict for one candidate in a selection pass, or null when the cached
     * fact is not there yet and retrying later is the only honest option.
     */
    private fun availabilityForLocked(candidate: Transcriber, probe: Boolean): BackendAvailability? {
        if (!probe) return candidate.peekAvailability()
        if (!candidate.availabilityPeekSupported) return safeAvailability(candidate)
        candidate.peekAvailability()?.let { return it }
        // No cached fact: let the backend start its async probe, then never
        // bind on a non-null isAvailable alone (an in-flight probe is not
        // availability - defect A). Re-read the cache after the kick.
        val kick = safeAvailability(candidate)
        candidate.peekAvailability()?.let { return it }
        if (kick.pending) return kick
        if (kick.available) {
            // The backend claims available but exposes no cached evidence:
            // defer instead of binding optimistically.
            return BackendAvailability(candidate.id, false, "availability not cached yet", pending = true)
        }
        return kick
    }

    /** True when a deferred candidate's async probe still has no cached verdict. */
    private fun hasUnresolvedDeferred(): Boolean =
        deferredIds.any { id ->
            id !in excluded && backends.any { it.id == id && it.peekAvailability() == null }
        }

    /**
     * True while AUTO may still bind later (nothing bound, not exhausted, and a
     * candidate's probe is unresolved). The pipeline uses this to keep its
     * drain threads alive instead of finalizing a call whose engine is merely
     * not ready yet.
     */
    fun canStillBind(): Boolean = synchronized(lock) {
        if (active != null || exhausted || binding != null) return false
        deferredIds.isNotEmpty() || backends.any { candidate ->
            candidate.id !in excluded && candidate.availabilityPeekSupported &&
                candidate.peekAvailability()?.let { it.pending } ?: true
        }
    }

    private fun applyDecision(decision: Decision) {
        decision.reports.forEach { reason -> safe { listener.onUnavailable(reason) } }
        if (decision.finalLoss.isNotEmpty()) {
            val gapBackend = decision.bound?.id
                ?: synchronized(lock) { retired.lastOrNull()?.id }
                ?: backends.firstOrNull()?.id
            if (gapBackend != null) {
                decision.finalLoss.forEach { (direction, samples) ->
                    if (samples > 0L) safe { listener.onGap(gapBackend, direction, GAP_STARTUP_OVERFLOW) }
                }
            }
        }
        if (decision.allBackends) {
            safe { listener.onUnavailable(UnavailableReason.AllBackends) }
        }
        if (decision.bound != null) flushPreStart()
    }

    /**
     * Delivers the retained pre-roll to the bound backend in arrival order.
     * While this runs, [pushPcm] keeps buffering ([flushing]), so newer audio
     * can never overtake the backlog; the loop repeats until the buffer is
     * empty.
     */
    private fun flushPreStart() {
        while (true) {
            val chunks: List<PcmChunk>
            val dropped: Map<PcmTapDirection, Long>
            val backend: Transcriber
            val done: Boolean
            synchronized(lock) {
                backend = active ?: run { flushing = false; return }
                done = preStartBuffer.isEmpty() && preStartDropped.isEmpty()
                flushing = !done
                chunks = preStartBuffer.toList()
                preStartBuffer.clear()
                preStartSamples = 0L
                dropped = LinkedHashMap(preStartDropped)
                preStartDropped.clear()
            }
            if (done) {
                safe { backend.startupAudioDelivered() }
                return
            }
            dropped.forEach { (direction, samples) ->
                if (samples > 0L) safe { listener.onGap(backend.id, direction, GAP_STARTUP_OVERFLOW) }
            }
            for (chunk in chunks) safe { backend.pushPcm(chunk) }
        }
    }

    /** AUTO order first, then the legacy spike order; a manual choice filters first. */
    private fun orderedCandidates(): List<Transcriber> {
        val ordered = if (requested != null) {
            backends.filter { it.id == requested }
        } else {
            backends
        }
        return ordered.sortedBy { priorityOf(it.id) }
    }

    // ------------------------------------------------------------------
    // Pre-start buffer
    // ------------------------------------------------------------------

    private fun bufferLocked(chunk: PcmChunk) {
        val samples = chunk.samples.size
        if (samples <= 0) return
        if (samples > preStartCapacitySamples) {
            // One chunk larger than the whole allowance: keep nothing of it,
            // count it as lost for its direction.
            preStartDropped.merge(chunk.direction, samples.toLong(), Long::plus)
            return
        }
        while (preStartBuffer.isNotEmpty() && preStartSamples + samples > preStartCapacitySamples) {
            val evicted = preStartBuffer.removeFirst()
            preStartSamples -= evicted.samples.size
            preStartDropped.merge(evicted.direction, evicted.samples.size.toLong(), Long::plus)
        }
        preStartBuffer.addLast(chunk)
        preStartSamples += samples
    }

    /** Buffered + evicted samples per direction, for a final honest gap. */
    private fun finalLossLocked(): Map<PcmTapDirection, Long> {
        val loss = LinkedHashMap(preStartDropped)
        for (chunk in preStartBuffer) {
            loss.merge(chunk.direction, chunk.samples.size.toLong(), Long::plus)
        }
        return loss
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun safeAvailability(candidate: Transcriber): BackendAvailability =
        runCatching { candidate.isAvailable() }.getOrElse { err ->
            BackendAvailability(candidate.id, false, "availability crashed category=" + err.javaClass.simpleName)
        }

    private fun loudReason(candidate: Transcriber, verdict: BackendAvailability): String =
        verdict.reason?.takeIf { it.isNotBlank() }
            ?: "unavailable without reason category=contract-violation backend=" + candidate.id

    private fun safe(block: () -> Unit) {
        runCatching { block() }
    }

    /**
     * AUTO order (#834): product engines in preference order, then the legacy
     * spike chain. ADVANCED before BASIC before the NPU backend before
     * MOONSHINE per the captions design; the spike stubs keep their
     * historical relative order.
     */
    private fun priorityOf(id: TranscriptionBackendId): Int = when (id) {
        TranscriptionBackendId.MLKIT_ADVANCED -> 0
        TranscriptionBackendId.MLKIT_BASIC -> 1
        TranscriptionBackendId.NEMOTRON -> 2
        TranscriptionBackendId.MOONSHINE -> 3
        TranscriptionBackendId.LITERT -> 4
        TranscriptionBackendId.ORT_QNN -> 5
        TranscriptionBackendId.WHISPER_CPP -> 6
    }

    companion object {
        /** 20 s at 16 kHz, both legs together. */
        const val DEFAULT_PRE_START_CAPACITY_SAMPLES: Int = 16_000 * 20

        /** Gap category when retained audio had to be evicted before the backend was ready. */
        const val GAP_STARTUP_OVERFLOW: String = "startup_overflow"

        /** Gap category when the call ended with audio no backend ever decoded. */
        const val GAP_CALL_ENDED: String = "call_ended_no_engine"

        /** Minimum spacing of idle-drain retries. */
        const val RETRY_MIN_INTERVAL_MS: Long = 500L
    }
}
