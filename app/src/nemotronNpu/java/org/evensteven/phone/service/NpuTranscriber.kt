package org.evensteven.phone.service

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.phone.service.moonshine.MoonshineBackendCore
import org.evensteven.phone.service.nemotron.NemotronTuning
import org.evensteven.phone.service.nemotron.NpuRetryPolicy
import org.evensteven.phone.service.nemotron.TwoSideLoop
import org.evensteven.phone.service.nemotron.startOnce
import org.evensteven.phone.service.npu.DeviceNpuCaptionsCheck
import org.evensteven.phone.service.npu.NpuCaptionsCheck
import org.evensteven.phone.service.npucaption.CaptionBackend
import org.evensteven.phone.service.npucaption.CpuCaptions
import org.evensteven.phone.service.npucaption.NpuCaptionLeaseGuard
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.RtfSnapshot
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriberCapability
import org.evensteven.phone.sip.TranscriptionBackendId

/**
 * Lab Nemotron captions (#834): one [Transcriber] with id NEMOTRON backed
 * solely by the `:npu` process service, which runs the selected pack on the
 * NPU or, on the experimental CPU route, on the processor. There is no
 * fallback from one to the other: [NpuRetryPolicy] allows one retry of the `:npu`
 * process per call after a crash or a lost binder, then captions stop -
 * this backend reports unavailable (the pipeline's existing unavailable
 * state) with a `[gap]` per side for the lost audio, and the call itself
 * is never touched.
 *
 * [pushPcm] never makes a binder call (it runs on the caption drain
 * thread; the service is fed from the session's own sender thread).
 * Switching - retry or stop - happens on the retry thread, never on an
 * audio thread. Support is gated by [captionsCheck] before any session is
 * opened for a call.
 */
class NpuTranscriber(
    context: Context,
    private val sink: CaptionSink,
    private val captionsCheck: NpuCaptionsCheck = DeviceNpuCaptionsCheck(context),
) : Transcriber {

    override val id = TranscriptionBackendId.NEMOTRON
    override val capabilities = setOf(TranscriberCapability.PUSH)

    private enum class Mode { UNDECIDED, NPU, SWITCHING, DEAD, STOPPED }

    private val appContext: Context = context.applicationContext
    private val policy = NpuRetryPolicy(SystemClock::elapsedRealtime, loadTimeoutMs())
    private val config = NemotronTuning.config()

    private val routeLock = Any()
    private val decideLock = Any()

    @Volatile private var mode: Mode = Mode.UNDECIDED
    @Volatile private var supportReason: NpuCaptionsCheck.Reason? = null
    @Volatile private var startRequested = false
    @Volatile private var session: NpuSession? = null
    @Volatile private var npuCore: MoonshineBackendCore? = null
    @Volatile private var npuDecoders: Map<PcmTapDirection, NpuNemotronDecoder>? = null
    private var npuLoop: TwoSideLoop? = null

    /** One for the whole call, so the retry's decoders carry on with the line numbers. */
    private val decoderSource = NpuDecoders(policy)
    private var npuThread: Thread? = null
    private var retryThread: Thread? = null
    private var lastLoadSeq = 0L

    // The core whose legs were already marked abandoned (guarded by routeLock).
    private var abandonedForCore: MoonshineBackendCore? = null

    private val startedOnce = AtomicBoolean(false)
    private val stoppedOnce = AtomicBoolean(false)
    private val probeKicked = AtomicBoolean(false)

    /**
     * The pack lease against settings removal/downloading (#834): taken
     * before the first bind, held across the one retry, released exactly
     * once on every end - stop, give-up, or a dead `:npu` binder.
     */
    private val lease = NpuCaptionLeaseGuard(NpuModelPacks.selected().id)

    private fun acquireLease() {
        lease.acquireOnce { !stoppedOnce.get() }
    }

    private fun releaseLease() {
        lease.releaseOnce()
    }

    // All guarded by routeLock.
    private val pending = ArrayDeque<PcmChunk>()
    private var pendingSamples = 0L
    private var startupDelivered = false
    private val pendingDroppedKeys = EnumMap<PcmTapDirection, CaptionKey>(PcmTapDirection::class.java)
    private val lastKeyBySide = EnumMap<PcmTapDirection, CaptionKey>(PcmTapDirection::class.java)
    private val decodingWanted = EnumMap<PcmTapDirection, Boolean>(PcmTapDirection::class.java)
        .apply { PcmTapDirection.entries.forEach { put(it, true) } }

    override fun isAvailable(): BackendAvailability {
        if (stoppedOnce.get()) return unavailable("stopped")
        return when (mode) {
            Mode.UNDECIDED -> {
                kickProbe()
                BackendAvailability(id, false, "npu service probe pending", pending = true)
            }
            else -> currentVerdict()
        }
    }

    override fun peekAvailability(): BackendAvailability? {
        if (mode == Mode.UNDECIDED) {
            return if (probeKicked.get()) {
                BackendAvailability(id, false, "npu service probe pending", pending = true)
            } else {
                null
            }
        }
        return currentVerdict()
    }

    override val availabilityPeekSupported: Boolean get() = true

    /**
     * Probes support and the service while the call rings: support check,
     * bind, version, can-run and model load inside the probe budget, on
     * this background thread. A main-thread caller gets the same probe on
     * its own thread instead.
     */
    override fun prepare(): BackendAvailability {
        if (stoppedOnce.get()) return unavailable("stopped")
        if (mode == Mode.NPU || mode == Mode.DEAD) return currentVerdict()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            kickProbe()
            return BackendAvailability(id, false, "npu service probe pending", pending = true)
        }
        return decideNow()
    }

    private fun kickProbe() {
        if (!probeKicked.compareAndSet(false, true)) return
        Thread({ decideNow() }, "npu-probe").apply { isDaemon = true }.start()
    }

    /** The one decision pass: support gate first, then the NPU session (one retry inside). */
    private fun decideNow(): BackendAvailability {
        synchronized(decideLock) {
            if (stoppedOnce.get()) return unavailable("stopped")
            if (mode == Mode.NPU || mode == Mode.DEAD) return currentVerdict()

            val support = runCatching { captionsCheck.result() }.getOrElse { error ->
                Log.i(TAG, "npu support check failed category=${error.javaClass.simpleName}")
                NpuCaptionsCheck.Result.Unsupported(NpuCaptionsCheck.Reason.BACKEND_OPEN_FAILED)
            }
            if (stoppedOnce.get()) return unavailable("stopped")
            if (support is NpuCaptionsCheck.Result.Unsupported) {
                releaseLease()
                supportReason = support.reason
                synchronized(routeLock) { if (mode == Mode.UNDECIDED) mode = Mode.DEAD }
                Log.i(TAG, "captions engine=npu-service unavailable reason=${support.reason.token}")
                return unavailable("npu unsupported reason=${support.reason.token}")
            }
            if (stoppedOnce.get()) return unavailable("stopped")

            while (true) {
                if (stoppedOnce.get()) {
                    releaseLease()
                    return unavailable("stopped")
                }
                acquireLease()
                if (policy.state == NpuRetryPolicy.State.UNDECIDED) policy.beginProbe()
                val deadline = SystemClock.elapsedRealtime() + policy.loadTimeoutMs
                val sess = NpuSession(appContext, policy) { Log.i(TAG, it) }
                session = sess
                val npuOk = try {
                    sess.bind() && sess.handshake(deadline)
                } catch (e: RuntimeException) {
                    Log.i(TAG, "probe failed category=${e.javaClass.simpleName}")
                    false
                }

                if (!stoppedOnce.get() && npuOk && policy.markReady()) {
                    synchronized(routeLock) { if (mode == Mode.UNDECIDED) mode = Mode.NPU }
                    Log.i(TAG, "captions engine=npu-service")
                    maybeStartAfterDecision()
                    return BackendAvailability(id, true, null)
                }

                runCatching { sess.close() }
                if (session === sess) session = null
                if (stoppedOnce.get()) {
                    releaseLease()
                    return unavailable("stopped")
                }

                when (policy.onProbeFailed()) {
                    NpuRetryPolicy.Decision.RETRY -> {
                        Log.i(
                            TAG,
                            "npu retry reason=${policy.failureReason?.token} attempt=${policy.attempt}",
                        )
                        continue
                    }
                    NpuRetryPolicy.Decision.GIVE_UP -> {
                        releaseLease()
                        synchronized(routeLock) { if (mode == Mode.UNDECIDED) mode = Mode.DEAD }
                        Log.i(
                            TAG,
                            "captions engine=npu-service unavailable reason=${policy.failureReason?.token}",
                        )
                        return unavailable(deadReason())
                    }
                    NpuRetryPolicy.Decision.NONE -> {
                        releaseLease()
                        return unavailable("stopped")
                    }
                }
            }
        }
    }

    override fun start() {
        if (!startedOnce.compareAndSet(false, true)) return
        startRequested = true
        when (mode) {
            Mode.NPU -> startNpu()
            Mode.UNDECIDED -> kickProbe() // decideNow starts us via maybeStartAfterDecision
            else -> Unit
        }
    }

    private fun maybeStartAfterDecision() {
        if (!startRequested || stoppedOnce.get()) return
        if (mode == Mode.NPU) startNpu()
    }

    private fun startNpu() {
        val sess = session
        val started = startOnce(
            running = { npuCore != null },
            start = { sess != null && startDecoders(sess) },
            // The session vanished or died between the decision and the
            // start: this call's one retry (or the stop) applies from here.
            onFailed = { failStart(sess) },
        )
        if (!started) return
        val gaps = synchronized(routeLock) { flushPendingLocked() }
        gaps.forEach { sink.onGap(it, GAP_CATEGORY) }
    }

    /** Creates decoders/core/threads for [sess] if it is the live, ready session. Caller holds no lock. */
    private fun startDecoders(sess: NpuSession): Boolean {
        val decoders = decoderSource.create(sess)
        val core = MoonshineBackendCore(
            sink = sink,
            decoderFactory = { decoders.getValue(it) },
            config = config,
            nowMs = SystemClock::elapsedRealtime,
        )
        val loop = TwoSideLoop(
            core,
            idle = { SystemClock.sleep(config.pollMs) },
            onRound = {
                decoders.values.forEach { it.poll() }
                // A thread that outlived the restart must not judge the new session.
                if (session === sess) tickPolicy()
            },
        )
        // Core creation, thread starts and the stopped/mode/session
        // re-checks happen under routeLock: stop() sets STOPPED under
        // the same lock, so it either runs first (and this start is
        // refused) or it runs after both threads exist (and its join
        // sees them).
        return synchronized(routeLock) {
            if (npuCore != null || stoppedOnce.get() ||
                (mode != Mode.NPU && mode != Mode.SWITCHING) ||
                session !== sess || !sess.opened || sess.isClosed() || !policy.acceptsEvents()
            ) {
                false
            } else {
                decodingWanted.entries.forEach { core.setDecoding(it.key, it.value) }
                npuCore = core
                npuDecoders = decoders
                npuLoop = loop
                mode = Mode.NPU
                if (!startupDelivered) core.awaitStartupAudio()
                core.start()
                // Before the thread runs: audio kept while the model loaded is
                // start-up backlog. Handed over later it overflowed the queue,
                // and the leg took that for a phone that cannot keep up.
                while (pending.isNotEmpty()) core.pushPcm(pending.removeFirst())
                pendingSamples = 0L
                npuThread = Thread({ loop.run() }, "nemotron-npu-decode").apply {
                    isDaemon = true
                    start()
                }
                startRetryThreadLocked()
                true
            }
        }
    }

    /** Caller holds [routeLock]. */
    private fun startRetryThreadLocked() {
        val existing = retryThread
        if (existing != null && existing.isAlive) return
        retryThread = Thread({ retryLoop() }, "nemotron-npu-retry").apply {
            isDaemon = true
            start()
        }
    }

    private fun ensureRetryThread() {
        synchronized(routeLock) { startRetryThreadLocked() }
    }

    /** The session died between the decision and the first start: retry once, or stop. */
    private fun failStart(sess: NpuSession?) {
        if (stoppedOnce.get()) return
        // A retry (or the stop) is already in flight from an earlier start
        // attempt on another thread: never spend the policy twice.
        if (policy.state == NpuRetryPolicy.State.PROBING ||
            policy.state == NpuRetryPolicy.State.DEAD
        ) {
            ensureRetryThread()
            return
        }
        val decision = when {
            sess != null && sess.binderDead -> policy.onBinderDeath()
            else -> policy.onProbeFailed()
        }
        runCatching { sess?.close() }
        if (session === sess) session = null
        when (decision) {
            NpuRetryPolicy.Decision.RETRY -> {
                Log.i(TAG, "npu retry reason=${policy.failureReason?.token} attempt=${policy.attempt}")
                // The retry thread polls the policy state and runs the retry.
                ensureRetryThread()
            }
            NpuRetryPolicy.Decision.GIVE_UP -> doGiveUp()
            NpuRetryPolicy.Decision.NONE -> Unit
        }
    }

    /**
     * Policy checks on the decoder thread. A trigger only transitions the
     * policy (READY -> PROBING for the retry, -> DEAD to stop); acting on it
     * is the retry thread's job, which polls that state - including a
     * transition a decoder error poll already made in [NpuNemotronDecoder.poll]
     * before this round ran. Triggers are therefore only fired while READY:
     * in PROBING the dead session's binder/death/load facts must not fail
     * the retry attempt before it has even bound.
     */
    private fun tickPolicy() {
        if (stoppedOnce.get() || !policy.acceptsEvents()) return
        val sess = session ?: return
        if (sess.binderDead) {
            policy.onBinderDeath()
            return
        }
        if (sess.loadSeq != lastLoadSeq) {
            lastLoadSeq = sess.loadSeq
            if (policy.onLoad(sess.latestLoad) != NpuRetryPolicy.Decision.NONE) return
        }
        val core = npuCore
        val waiting = sess.hasWaitingAudio() ||
            (core != null && PcmTapDirection.entries.any { core.leg(it).queueSize() > 0 })
        policy.noteAudioWaiting(waiting)
        policy.checkTimeouts()
    }

    /**
     * Polls the policy state (the lab fallback loop's shape): PROBING while
     * bound means a failure consumed the first attempt and the one retry
     * is due; DEAD means stop captions. While [doRetry] itself runs, mode
     * is SWITCHING and this loop is busy inside it, so it cannot re-enter.
     */
    private fun retryLoop() {
        while (!stoppedOnce.get() && mode != Mode.DEAD) {
            when {
                mode == Mode.NPU && policy.state == NpuRetryPolicy.State.DEAD -> {
                    doGiveUp()
                    return
                }
                mode == Mode.NPU && policy.state == NpuRetryPolicy.State.PROBING -> {
                    doRetry()
                    continue
                }
                else -> Unit
            }
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    /**
     * The one mid-call retry, on the retry thread: tear the dead session
     * and its decoders down (one `[gap]` per side for lost audio), bind a
     * fresh `:npu` session, and restart both decoders together. If the
     * retry also fails, captions stop via [doGiveUpAfterTeardown].
     */
    private fun doRetry() {
        if (stoppedOnce.get()) return
        teardownNpu()
        if (stoppedOnce.get()) return
        if (policy.state == NpuRetryPolicy.State.DEAD) {
            doGiveUpAfterTeardown()
            return
        }
        if (policy.state != NpuRetryPolicy.State.PROBING) return

        acquireLease()
        val sess = NpuSession(appContext, policy) { Log.i(TAG, it) }
        session = sess
        val deadline = SystemClock.elapsedRealtime() + policy.loadTimeoutMs
        val npuOk = try {
            sess.bind() && sess.handshake(deadline)
        } catch (e: RuntimeException) {
            Log.i(TAG, "retry failed category=${e.javaClass.simpleName}")
            false
        }
        if (!stoppedOnce.get() && npuOk && policy.markReady() && startDecoders(sess)) {
            val gaps = synchronized(routeLock) { flushPendingLocked() }
            gaps.forEach { sink.onGap(it, GAP_CATEGORY) }
            Log.i(TAG, "npu retry succeeded attempt=${policy.attempt}")
            return
        }

        runCatching { sess.close() }
        if (session === sess) session = null
        if (stoppedOnce.get()) return
        if (policy.state == NpuRetryPolicy.State.DEAD || policy.state == NpuRetryPolicy.State.READY) {
            // DEAD: a second failure already consumed the retry. READY with
            // decoders that would not start is the same failed attempt.
            if (policy.state == NpuRetryPolicy.State.READY) policy.onProbeFailed()
            doGiveUpAfterTeardown()
            return
        }
        when (policy.onProbeFailed()) {
            NpuRetryPolicy.Decision.GIVE_UP -> doGiveUpAfterTeardown()
            NpuRetryPolicy.Decision.RETRY ->
                // Unreachable by construction (the retry is already used);
                // never loop a third attempt inside one call.
                doGiveUpAfterTeardown()
            NpuRetryPolicy.Decision.NONE -> Unit // closed during the bind: stop() owns it
        }
    }

    /** Stops captions for this call: unavailable state (via peek) plus gaps, never the call. */
    private fun doGiveUp() {
        if (stoppedOnce.get()) return
        teardownNpu()
        doGiveUpAfterTeardown()
    }

    private fun doGiveUpAfterTeardown() {
        if (stoppedOnce.get()) return
        releaseLease()
        val gaps = synchronized(routeLock) {
            mode = Mode.DEAD
            val result = pendingDroppedKeys.values.toMutableList()
            pendingDroppedKeys.clear()
            val seen = HashSet<PcmTapDirection>()
            pending.forEach { if (seen.add(it.direction)) result.add(keyOf(it)) }
            pending.clear()
            pendingSamples = 0L
            result
        }
        gaps.forEach { sink.onGap(it, GAP_CATEGORY) }
        Log.i(
            TAG,
            "captions engine=npu-service unavailable reason=${policy.failureReason?.token} " +
                "droppedAudio=${session?.droppedAudio ?: 0L}",
        )
    }

    /**
     * Tears the live session and decoders down: lost audio is one `[gap]`
     * per side unless the stopping legs already said so. Idempotent; safe
     * when nothing was ever started. Runs on the retry thread, on the
     * start thread (first-start failure) or from [stop] via its own path.
     */
    private fun teardownNpu() {
        synchronized(routeLock) { if (mode == Mode.NPU) mode = Mode.SWITCHING }
        val core = npuCore
        val thread = npuThread
        val loop = npuLoop
        val sess = session
        val decoders = npuDecoders
        val gapsBefore = PcmTapDirection.entries.associateWith { core?.leg(it)?.gapsEmitted ?: 0L }
        val lostBySide = PcmTapDirection.entries.associateWith { side ->
            (core?.leg(side)?.queueSize() ?: 0) > 0 || (sess?.hasWaitingAudio(sideOf(side)) == true)
        }
        runCatching { sess?.close() }
        core?.requestStop()
        thread?.let { decoderThread ->
            runCatching { decoderThread.join(config.stopDrainBoundMs + STOP_JOIN_SLACK_MS) }
            if (decoderThread.isAlive) markAbandonedOnce(core, loop)
        }
        // Audio the decoder refused after the policy stopped accepting
        // events was consumed from the leg queues during the switch
        // window, so it is invisible in the snapshot above; the decoders
        // counted it (read after the join, decoder thread done).
        val refusedBySide = PcmTapDirection.entries.associateWith { side ->
            decoders?.get(side)?.droppedRefused == true
        }
        lostBySide.entries.forEach { entry ->
            if (!entry.value && refusedBySide[entry.key] != true) {
                return@forEach
            }
            val side = entry.key
            val legGapped = (core?.leg(side)?.gapsEmitted ?: 0L) > (gapsBefore[side] ?: 0L)
            val key = synchronized(routeLock) { lastKeyBySide[side] }
            if (!legGapped && key != null) sink.onGap(key, GAP_CATEGORY)
        }
        synchronized(routeLock) {
            if (npuCore === core) npuCore = null
            if (npuDecoders === decoders) npuDecoders = null
            if (npuLoop === loop) npuLoop = null
            if (npuThread === thread) npuThread = null
        }
    }

    /** Marks [core]'s unfinished legs abandoned once, whichever teardown gets there first. */
    private fun markAbandonedOnce(core: MoonshineBackendCore?, loop: TwoSideLoop?) {
        if (core == null || loop == null) return
        val first = synchronized(routeLock) {
            if (abandonedForCore === core) false else {
                abandonedForCore = core
                true
            }
        }
        if (!first) return
        loop.unfinished().forEach { core.leg(it).markAbandoned() }
    }

    override fun startupAudioDelivered() {
        synchronized(routeLock) {
            startupDelivered = true
            npuCore?.startupAudioDelivered()
        }
    }

    override fun pushPcm(chunk: PcmChunk) {
        val droppedKeys = ArrayList<CaptionKey>()
        synchronized(routeLock) {
            lastKeyBySide[chunk.direction] = keyOf(chunk)
            when (mode) {
                Mode.NPU -> {
                    val core = npuCore
                    // The core push only copies into the bounded leg queue; the
                    // binder is fed later, from the session's sender thread.
                    if (core != null) core.pushPcm(chunk) else offerPendingLocked(chunk, droppedKeys)
                }
                Mode.DEAD, Mode.STOPPED -> Unit // dropped; the give-up/stop already reported the loss
                else -> offerPendingLocked(chunk, droppedKeys)
            }
        }
        droppedKeys.forEach { sink.onGap(it, GAP_CATEGORY) }
    }

    /** Caller holds [routeLock]. Keeps the newest audio inside the bound, drops the oldest. */
    private fun offerPendingLocked(chunk: PcmChunk, droppedKeys: MutableList<CaptionKey>) {
        val copy = PcmChunk(
            chunk.callKey, chunk.direction, chunk.generation, chunk.startSeq,
            chunk.samples.copyOf(), chunk.capturedAtMs,
        )
        while (pending.isNotEmpty() && pendingSamples + copy.samples.size > PENDING_CAP_SAMPLES) {
            val evicted = pending.removeFirst()
            pendingSamples -= evicted.samples.size
            notePendingDroppedLocked(evicted, droppedKeys)
        }
        if (pendingSamples + copy.samples.size > PENDING_CAP_SAMPLES) {
            notePendingDroppedLocked(copy, droppedKeys)
            return
        }
        pending.addLast(copy)
        pendingSamples += copy.samples.size
    }

    private fun notePendingDroppedLocked(chunk: PcmChunk, droppedKeys: MutableList<CaptionKey>) {
        if (pendingDroppedKeys.putIfAbsent(chunk.direction, keyOf(chunk)) == null) {
            droppedKeys.add(keyOf(chunk))
        }
    }

    /**
     * Caller holds [routeLock]. Pending audio follows into the restarted
     * decoders in arrival order; returns the dropped-audio gap keys for
     * the caller to emit. Outside [Mode.NPU] the audio stays buffered for
     * the retry (bounded) - [doGiveUpAfterTeardown] reports it as gaps.
     */
    private fun flushPendingLocked(): List<CaptionKey> {
        val gaps = pendingDroppedKeys.values.toList()
        val core = npuCore
        if (mode != Mode.NPU || core == null) return gaps
        pendingDroppedKeys.clear()
        while (pending.isNotEmpty()) core.pushPcm(pending.removeFirst())
        pendingSamples = 0L
        return gaps
    }

    override fun setDecoding(direction: PcmTapDirection, on: Boolean) {
        synchronized(routeLock) { decodingWanted[direction] = on }
        npuCore?.setDecoding(direction, on)
    }

    override fun stop() {
        if (!stoppedOnce.compareAndSet(false, true)) return
        policy.close()
        val pendingGaps = ArrayList<CaptionKey>()
        synchronized(routeLock) {
            mode = Mode.STOPPED
            if (pending.isNotEmpty()) {
                // Audio that never reached an engine is a loss worth a [gap] per side.
                val seen = HashSet<PcmTapDirection>()
                pending.forEach { if (seen.add(it.direction)) pendingGaps.add(keyOf(it)) }
            }
            pendingGaps.addAll(pendingDroppedKeys.values)
            pending.clear()
            pendingSamples = 0L
            pendingDroppedKeys.clear()
        }
        runCatching { session?.close() }
        val core = npuCore
        val loop = npuLoop
        core?.requestStop()
        npuThread?.let { thread ->
            runCatching { thread.join(config.stopDrainBoundMs + STOP_JOIN_SLACK_MS) }
            if (thread.isAlive) markAbandonedOnce(core, loop)
        }
        pendingGaps.forEach { sink.onGap(it, GAP_CATEGORY) }
        retryThread?.interrupt()
        // Released last: the files must stay put while decoders drain.
        releaseLease()
    }

    override fun rtfSnapshot(): RtfSnapshot? =
        if (mode == Mode.NPU) {
            npuCore?.rtfSnapshot()?.takeIf { it.near != null || it.far != null }
        } else {
            null
        }

    private fun currentVerdict(): BackendAvailability = when (mode) {
        Mode.STOPPED -> unavailable("stopped")
        Mode.DEAD -> unavailable(deadReason())
        Mode.SWITCHING -> BackendAvailability(id, false, "npu retry pending", pending = true)
        Mode.NPU -> when (policy.state) {
            NpuRetryPolicy.State.READY -> BackendAvailability(id, true, null)
            NpuRetryPolicy.State.PROBING ->
                BackendAvailability(id, false, "npu service probe pending", pending = true)
            NpuRetryPolicy.State.DEAD -> unavailable(deadReason())
            NpuRetryPolicy.State.CLOSED -> unavailable("stopped")
            NpuRetryPolicy.State.UNDECIDED ->
                BackendAvailability(id, false, "npu service probe pending", pending = true)
        }
        Mode.UNDECIDED -> BackendAvailability(id, false, "npu service probe pending", pending = true)
    }

    private fun deadReason(): String =
        "npu unavailable reason=${supportReason?.token ?: policy.failureReason?.token ?: "unknown"}"

    private fun sideOf(direction: PcmTapDirection): Int =
        if (direction == PcmTapDirection.NEAR) NpuProtocol.SIDE_NEAR else NpuProtocol.SIDE_FAR

    private fun keyOf(chunk: PcmChunk): CaptionKey = CaptionKey(
        callGeneration = chunk.generation,
        direction = chunk.direction,
        engineUtteranceId = 0L,
        revision = 0,
        capturedAtMs = chunk.capturedAtMs,
    )

    private fun unavailable(reason: String) = BackendAvailability(id, false, reason)

    private companion object {
        fun loadTimeoutMs(): Long =
            if (NpuModelPacks.selected().backend == CaptionBackend.CPU) CpuCaptions.LOAD_TIMEOUT_MS
            else NpuRetryPolicy.PROBE_LOAD_TIMEOUT_MS

        const val TAG = "NemotronBackend"
        const val GAP_CATEGORY = "npu_unavailable"
        const val STOP_JOIN_SLACK_MS = 4_000L

        /** 5 s of 16 kHz audio held while the probe or the retry runs. */
        const val PENDING_CAP_SAMPLES = 16_000 * 5
    }
}
