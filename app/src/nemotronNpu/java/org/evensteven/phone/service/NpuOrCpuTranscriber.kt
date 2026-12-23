package org.evensteven.phone.service

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.phone.service.moonshine.MoonshineBackendCore
import org.evensteven.phone.service.nemotron.NemotronTuning
import org.evensteven.phone.service.nemotron.NpuFallbackPolicy
import org.evensteven.phone.service.nemotron.TwoSideLoop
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
 * Lab Nemotron captions (#834): the NPU service first, the CPU engine as the
 * automatic fallback. One [Transcriber] with id NEMOTRON, so the engine
 * above never sees the switch; [NpuFallbackPolicy] decides when, at most
 * once and never back, both sides together.
 *
 * Only one model is ever loaded in this process: the CPU delegate is
 * created and its model loaded only when the policy chooses the CPU or the
 * call falls back to it. [pushPcm] never makes a binder call (it runs on
 * the caption drain thread, and the service is fed from the session's own
 * sender thread); switching happens on the fallback thread.
 */
class NpuOrCpuTranscriber(context: Context, private val sink: CaptionSink) : Transcriber {

    override val id = TranscriptionBackendId.NEMOTRON
    override val capabilities = setOf(TranscriberCapability.PUSH)

    private enum class Mode { UNDECIDED, NPU, CPU, CPU_DEAD, SWITCHING, STOPPED }

    private val appContext: Context = context.applicationContext
    private val policy = NpuFallbackPolicy(SystemClock::elapsedRealtime)
    private val config = NemotronTuning.config()

    private val routeLock = Any()
    private val decideLock = Any()

    @Volatile private var mode: Mode = Mode.UNDECIDED
    @Volatile private var cachedVerdict: BackendAvailability? = null
    @Volatile private var startRequested = false
    @Volatile private var session: NpuSession? = null
    @Volatile private var cpu: NemotronTranscriber? = null
    @Volatile private var npuCore: MoonshineBackendCore? = null
    @Volatile private var npuDecoders: Map<PcmTapDirection, NpuNemotronDecoder>? = null
    private var npuLoop: TwoSideLoop? = null
    private var npuThread: Thread? = null
    private var fallbackThread: Thread? = null
    private var lastLoadSeq = 0L

    private val startedOnce = AtomicBoolean(false)
    private val stoppedOnce = AtomicBoolean(false)
    private val probeKicked = AtomicBoolean(false)
    private val abandonedOnce = AtomicBoolean(false)

    /** Exactly one thread performs the switch to the CPU delegate. */
    private val cpuSwitchClaimed = AtomicBoolean(false)

    // All guarded by routeLock.
    private val pending = ArrayDeque<PcmChunk>()
    private var pendingSamples = 0L
    private val pendingDroppedKeys = EnumMap<PcmTapDirection, CaptionKey>(PcmTapDirection::class.java)
    private val lastKeyBySide = EnumMap<PcmTapDirection, CaptionKey>(PcmTapDirection::class.java)
    private val decodingWanted = EnumMap<PcmTapDirection, Boolean>(PcmTapDirection::class.java)
        .apply { PcmTapDirection.entries.forEach { put(it, true) } }

    override fun isAvailable(): BackendAvailability {
        if (stoppedOnce.get()) return unavailable("stopped")
        val cached = cachedVerdict
        if (cached != null) return cached
        when (mode) {
            Mode.NPU -> return BackendAvailability(id, true, null)
            Mode.CPU -> {
                val verdict = cpu?.isAvailable()
                if (verdict != null) return verdict
            }
            Mode.CPU_DEAD -> return unavailable("no engine available")
            Mode.STOPPED -> return unavailable("stopped")
            Mode.SWITCHING -> return BackendAvailability(id, false, "switching to CPU engine", pending = true)
            Mode.UNDECIDED -> {
                kickProbe()
                return BackendAvailability(id, false, "NPU service probe pending", pending = true)
            }
        }
        return unavailable("no engine available")
    }

    override fun peekAvailability(): BackendAvailability? {
        val cached = cachedVerdict
        if (cached != null) return cached
        return when (mode) {
            Mode.NPU -> BackendAvailability(id, true, null)
            Mode.CPU -> cpu?.isAvailable()
            Mode.CPU_DEAD -> unavailable("no engine available")
            Mode.STOPPED -> unavailable("stopped")
            Mode.SWITCHING -> BackendAvailability(id, false, "switching to CPU engine", pending = true)
            Mode.UNDECIDED -> if (probeKicked.get()) {
                BackendAvailability(id, false, "NPU service probe pending", pending = true)
            } else {
                null
            }
        }
    }

    override val availabilityPeekSupported: Boolean get() = true

    /**
     * Probes the service while the call rings: bind, version, can-run and
     * model load inside the 5 s budget, on this background thread. A
     * main-thread caller gets the same probe on its own thread instead.
     */
    override fun prepare(): BackendAvailability {
        if (stoppedOnce.get()) return unavailable("stopped")
        val cached = cachedVerdict
        if (cached != null && (mode == Mode.NPU || mode == Mode.CPU)) return cached
        if (Looper.myLooper() == Looper.getMainLooper()) {
            kickProbe()
            return BackendAvailability(id, false, "NPU service probe pending", pending = true)
        }
        return decideNow()
    }

    private fun kickProbe() {
        if (!probeKicked.compareAndSet(false, true)) return
        Thread({ decideNow() }, "npu-probe").apply { isDaemon = true }.start()
    }

    /** The one decision pass: NPU if the service answers in time, else the CPU engine (loaded here). */
    private fun decideNow(): BackendAvailability {
        synchronized(decideLock) {
            if (stoppedOnce.get()) return unavailable("stopped")
            val cached = cachedVerdict
            if (cached != null && (mode == Mode.NPU || mode == Mode.CPU)) return cached

            policy.beginProbe()
            val deadline = SystemClock.elapsedRealtime() + NpuFallbackPolicy.BIND_TIMEOUT_MS
            val sess = NpuSession(appContext, policy) { Log.i(TAG, it) }
            session = sess
            val npuOk = try {
                sess.bind() && sess.handshake(deadline)
            } catch (e: RuntimeException) {
                Log.i(TAG, "probe failed category=${e.javaClass.simpleName}")
                false
            }

            if (!stoppedOnce.get() && npuOk && policy.markNpuReady()) {
                synchronized(routeLock) { if (mode == Mode.UNDECIDED) mode = Mode.NPU }
                cachedVerdict = BackendAvailability(id, true, null)
                Log.i(TAG, "captions engine=npu-service")
                maybeStartAfterDecision()
                return cachedVerdict!!
            }

            // Not the NPU: over budget counts as the bind trigger, every other
            // refusal is the plain initial choice of the CPU engine.
            if (SystemClock.elapsedRealtime() > deadline) policy.checkTimeouts()
            if (policy.state == NpuFallbackPolicy.State.PROBING) policy.chooseCpu()
            sess.close()
            if (session === sess) session = null
            if (stoppedOnce.get()) return unavailable("stopped")

            val delegate = NemotronTranscriber(appContext, sink)
            cpu = delegate
            applyDecoding(delegate)
            val verdict = delegate.prepare()
            if (stoppedOnce.get()) {
                runCatching { delegate.stop() }
                return unavailable("stopped")
            }
            synchronized(routeLock) { if (mode == Mode.UNDECIDED) mode = Mode.CPU }
            cachedVerdict = verdict
            Log.i(TAG, "captions engine=cpu verdict=${verdict.available}")
            maybeStartAfterDecision()
            return verdict
        }
    }

    override fun start() {
        if (!startedOnce.compareAndSet(false, true)) return
        startRequested = true
        when (mode) {
            Mode.NPU -> startNpu()
            Mode.CPU -> synchronized(routeLock) { if (!stoppedOnce.get()) cpu?.start() }
            Mode.UNDECIDED -> kickProbe() // decideNow starts us via maybeStartAfterDecision
            else -> Unit
        }
    }

    private fun maybeStartAfterDecision() {
        if (!startRequested || stoppedOnce.get()) return
        when (mode) {
            Mode.NPU -> startNpu()
            Mode.CPU -> synchronized(routeLock) { if (!stoppedOnce.get()) cpu?.start() }
            else -> Unit
        }
    }

    private fun startNpu() {
        val sess = session ?: run {
            // The session vanished between decision and start: fall back now.
            switchToCpuNow()
            return
        }
        val decoders = PcmTapDirection.entries.associateWith { direction ->
            NpuNemotronDecoder(direction, sess, policy)
        }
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
                tickPolicy()
            },
        )
        // Core creation, thread starts and the stopped/mode/session
        // re-checks happen under routeLock: stop() sets STOPPED under
        // the same lock, so it either runs first (and this start is
        // refused) or it runs after both threads exist (and its join
        // sees them). Starting the threads after releasing the lock
        // let a racing stop() return before the decoder thread even
        // existed, and that thread then ran on a stopped transcriber.
        var sessionGone = false
        val started = synchronized(routeLock) {
            if (npuCore != null || stoppedOnce.get() || mode != Mode.NPU) {
                false
            } else if (session !== sess || !sess.opened || sess.isClosed() ||
                policy.state != NpuFallbackPolicy.State.NPU
            ) {
                // Session lost or policy already chose CPU before the
                // first start: this call performs the switch (the
                // once-only claim in switchToCpuNow keeps it single).
                sessionGone = true
                false
            } else {
                decodingWanted.entries.forEach { core.setDecoding(it.key, it.value) }
                npuCore = core
                npuDecoders = decoders
                npuLoop = loop
                core.start()
                npuThread = Thread({ loop.run() }, "nemotron-npu-decode").apply {
                    isDaemon = true
                    start()
                }
                fallbackThread = Thread({ fallbackLoop() }, "nemotron-npu-fallback").apply {
                    isDaemon = true
                    start()
                }
                true
            }
        }
        if (!started) {
            if (sessionGone) switchToCpuNow()
            return
        }
        val gaps = synchronized(routeLock) { flushPendingLocked() }
        gaps.forEach { sink.onGap(it, GAP_CATEGORY) }
    }

    /** Marks the legs abandoned once, whichever of stop/fallback gets there first. */
    private fun markAbandonedOnce() {
        if (!abandonedOnce.compareAndSet(false, true)) return
        val core = npuCore ?: return
        npuLoop?.unfinished()?.forEach { core.leg(it).markAbandoned() }
    }

    /** Policy checks on the decoder thread; the switch itself runs on the fallback thread. */
    private fun tickPolicy() {
        val sess = session ?: return
        if (sess.binderDead) {
            policy.onBinderDead()
            return
        }
        if (sess.loadSeq != lastLoadSeq) {
            lastLoadSeq = sess.loadSeq
            policy.onLoad(sess.latestLoad)
        }
        val core = npuCore
        val waiting = sess.hasWaitingAudio() ||
            (core != null && PcmTapDirection.entries.any { core.leg(it).queueSize() > 0 })
        policy.noteAudioWaiting(waiting)
        policy.checkTimeouts()
    }

    private fun fallbackLoop() {
        while (!stoppedOnce.get()) {
            if (policy.state == NpuFallbackPolicy.State.CPU) {
                doFallback()
                return
            }
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    /** The one mid-call switch, on the fallback thread. Both sides move together. */
    private fun doFallback() {
        val reason = policy.fallbackReason
        synchronized(routeLock) {
            if (mode != Mode.NPU) return
            mode = Mode.SWITCHING
        }
        val core = npuCore
        val gapsBefore = PcmTapDirection.entries.associateWith { core?.leg(it)?.gapsEmitted ?: 0L }
        val lostBySide = PcmTapDirection.entries.associateWith { side ->
            (core?.leg(side)?.queueSize() ?: 0) > 0 || (session?.hasWaitingAudio(sideOf(side)) == true)
        }
        session?.close()
        core?.requestStop()
        npuThread?.let { thread ->
            runCatching { thread.join(config.stopDrainBoundMs + STOP_JOIN_SLACK_MS) }
            if (thread.isAlive) markAbandonedOnce()
        }
        // Audio the decoder refused after the policy stopped accepting
        // NPU events was consumed from the leg queues during the switch
        // window, so it is invisible in the snapshot above; the
        // decoders counted it (read after the join, decoder thread done).
        val refusedBySide = PcmTapDirection.entries.associateWith { side ->
            npuDecoders?.get(side)?.droppedRefused == true
        }
        // Lost NPU audio is one [gap] per side, unless the stopping legs already said so.
        lostBySide.entries.forEach { entry ->
            if (!entry.value && refusedBySide[entry.key] != true) {
                return@forEach
            }
            val side = entry.key
            val legGapped = (core?.leg(side)?.gapsEmitted ?: 0L) > (gapsBefore[side] ?: 0L)
            val key = synchronized(routeLock) { lastKeyBySide[side] }
            if (!legGapped && key != null) sink.onGap(key, GAP_CATEGORY)
        }
        switchToCpuNow()
        Log.i(
            TAG,
            "npu fallback reason=${reason?.name} droppedAudio=${session?.droppedAudio ?: 0L}",
        )
    }

    /** Creates and starts the CPU delegate if it can run; buffered audio follows it. */
    private fun switchToCpuNow() {
        if (stoppedOnce.get()) return
        // One switch only: startNpu and the fallback thread can both
        // arrive here when the session dies as the policy flips. The
        // loser must not create a second, orphaned delegate.
        if (!cpuSwitchClaimed.compareAndSet(false, true)) return
        val delegate = NemotronTranscriber(appContext, sink)
        synchronized(routeLock) {
            if (mode == Mode.STOPPED) {
                runCatching { delegate.stop() }
                return
            }
            cpu = delegate
        }
        applyDecoding(delegate)
        val canRun = runCatching { delegate.isAvailable().available }.getOrElse { false }
        if (canRun) {
            // Start and the mode flip under the lock stop() sets STOPPED with,
            // so a racing stop either stops this delegate or prevents its start.
            val started = synchronized(routeLock) {
                if (stoppedOnce.get() || mode == Mode.STOPPED) {
                    runCatching { delegate.stop() }
                    false
                } else {
                    delegate.start()
                    mode = Mode.CPU
                    true
                }
            }
            if (!started) return
            val gaps = synchronized(routeLock) { flushPendingLocked() }
            gaps.forEach { sink.onGap(it, GAP_CATEGORY) }
        } else {
            val gaps = synchronized(routeLock) {
                mode = Mode.CPU_DEAD
                val result = pendingDroppedKeys.values.toMutableList()
                pendingDroppedKeys.clear()
                val seen = HashSet<PcmTapDirection>()
                pending.forEach { if (seen.add(it.direction)) result.add(keyOf(it)) }
                pending.clear()
                pendingSamples = 0L
                result
            }
            gaps.forEach { sink.onGap(it, GAP_CATEGORY) }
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
                Mode.CPU -> {
                    val delegate = cpu
                    if (delegate != null) delegate.pushPcm(chunk) else offerPendingLocked(chunk, droppedKeys)
                }
                Mode.CPU_DEAD, Mode.STOPPED -> Unit // dropped; the switch/stop already reported the loss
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
     * Caller holds [routeLock]. Pending audio follows the active engine, in
     * arrival order; returns the dropped-audio gap keys for the caller to emit.
     */
    private fun flushPendingLocked(): List<CaptionKey> {
        val gaps = pendingDroppedKeys.values.toList()
        pendingDroppedKeys.clear()
        val target: (PcmChunk) -> Unit = when (mode) {
            Mode.NPU -> npuCore?.let { core -> { chunk: PcmChunk -> core.pushPcm(chunk) } } ?: return gaps
            Mode.CPU -> cpu?.let { delegate -> { chunk: PcmChunk -> delegate.pushPcm(chunk) } } ?: return gaps
            else -> cpu?.let { delegate -> { chunk: PcmChunk -> delegate.pushPcm(chunk) } } ?: return gaps
        }
        while (pending.isNotEmpty()) target(pending.removeFirst())
        pendingSamples = 0L
        return gaps
    }

    override fun setDecoding(direction: PcmTapDirection, on: Boolean) {
        synchronized(routeLock) { decodingWanted[direction] = on }
        npuCore?.setDecoding(direction, on)
        cpu?.setDecoding(direction, on)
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
        session?.close()
        val core = npuCore
        core?.requestStop()
        npuThread?.let { thread ->
            runCatching { thread.join(config.stopDrainBoundMs + STOP_JOIN_SLACK_MS) }
            if (thread.isAlive) markAbandonedOnce()
        }
        pendingGaps.forEach { sink.onGap(it, GAP_CATEGORY) }
        fallbackThread?.interrupt()
        cpu?.stop()
    }

    override fun rtfSnapshot(): RtfSnapshot? =
        if (mode == Mode.CPU) cpu?.rtfSnapshot() else null

    private fun applyDecoding(delegate: NemotronTranscriber) {
        val wanted = synchronized(routeLock) { EnumMap<PcmTapDirection, Boolean>(decodingWanted) }
        wanted.entries.forEach { delegate.setDecoding(it.key, it.value) }
    }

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
        const val TAG = "NemotronBackend"
        const val GAP_CATEGORY = "npu_fallback"
        const val STOP_JOIN_SLACK_MS = 4_000L

        /** 5 s of 16 kHz audio held while the engine choice or the switch runs. */
        const val PENDING_CAP_SAMPLES = 16_000 * 5
    }
}
