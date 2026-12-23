package org.evensteven.phone.sip.baresip

import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.PcmTapSink
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #834 G1: app-side bridge from the pinned libbaresip PCM tap to the
 * engine-neutral [PcmTapSink].
 *
 * The native side ([BaresipTapBridge]) is an `aufilt` filter inside the JNI
 * shim: encode hook = NEAR (microphone/uplink), decode hook = FAR (peer
 * downlink). Its hooks only copy mono S16LE frames into per-leg lock-free
 * rings; this file owns the Kotlin pull side:
 *
 *  - [JniBaresipTapBridge] declares the JNI entry points (the native library
 *    is loaded here, app-side, exactly like the other baresip bridges).
 *  - [PcmTapDrainer] is one daemon thread per call that polls both rings,
 *    forwards frames to the sink tagged with the logical call key, converts
 *    native-ring overflow into an injected gap, and periodically logs
 *    category-only counters (rates, samples, drops - never sample content).
 *  - [NativeBaresipTapPort] decorates a [BaresipNativePort] and implements
 *    its tap hooks; everything else delegates unchanged.
 *
 * Threading: the baresip audio threads only touch the native rings. The
 * drainer is the single producer into the sink ([org.evensteven.phone.sip.PcmTapQueue]
 * is SPSC per leg), so the queue's producer lock never runs on an audio
 * thread. Nothing here allocates or blocks on the audio path.
 */
internal interface BaresipTapBridge {

    /** Enables/disables the native tap for [callId]; 0 = success. */
    fun enable(callId: String, enabled: Boolean): Int

    /** Copies up to [maxSamples] staged mono samples; < 0 = unknown call. */
    fun drain(callId: String, direction: PcmTapDirection, out: ShortArray, maxSamples: Int): Int

    /** Observed frame rate of [direction], 0 when unknown. */
    fun rate(callId: String, direction: PcmTapDirection): Int

    /**
     * Per-leg counters in [BaresipTapStats] slot order (NEAR block first),
     * or null when the call is unknown.
     */
    fun stats(callId: String): LongArray?

    /** Takes and clears the native overflow count of [direction]. */
    fun consumeGap(callId: String, direction: PcmTapDirection): Long

    /** Capture-time mic gate (K3); 0 = applied, < 0 = unknown call. */
    fun setMuted(callId: String, muted: Boolean): Int

    /** Capture-time hold gate (K3); 0 = applied, < 0 = unknown call. */
    fun setPaused(callId: String, paused: Boolean): Int
}

/** Slot layout of the native stats array; mirrors `pcm_tap_stat_slot` in the shim. */
internal object BaresipTapStats {
    const val SLOTS_PER_DIRECTION = 8
    const val TOTAL_SLOTS = SLOTS_PER_DIRECTION * 2

    const val RATE = 0
    const val CAPACITY = 1
    const val FILLED = 2
    const val ENQUEUED = 3
    const val DROPPED = 4
    const val OVERFLOWS = 5
    const val PENDING_GAP = 6
    const val REJECTED = 7

    /** Native ring ordinal: the shim's TAP_RING_NEAR = 0, TAP_RING_FAR = 1. */
    fun nativeDirection(direction: PcmTapDirection): Int = when (direction) {
        PcmTapDirection.NEAR -> 0
        PcmTapDirection.FAR -> 1
    }

    fun slot(direction: PcmTapDirection, field: Int): Int =
        nativeDirection(direction) * SLOTS_PER_DIRECTION + field
}

/** JNI bridge to the pinned shim's PCM tap entry points. */
internal class JniBaresipTapBridge : BaresipTapBridge {

    @Volatile
    private var loadOk = false

    // Same retry-until-success rule as the dialog bridge: attach can happen
    // before a later successful load, and loadLibrary on an already-loaded
    // library is a cheap no-op.
    private fun ensureLoaded(): Boolean {
        if (!loadOk) {
            loadOk = try {
                System.loadLibrary(LIBRARY_NAME)
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
        return loadOk
    }

    override fun enable(callId: String, enabled: Boolean): Int {
        if (!ensureLoaded()) return ERROR_LIBRARY_UNAVAILABLE
        return try {
            nativePcmTapEnableOp(callId, enabled)
        } catch (_: UnsatisfiedLinkError) {
            ERROR_LIBRARY_UNAVAILABLE
        }
    }

    override fun drain(callId: String, direction: PcmTapDirection, out: ShortArray, maxSamples: Int): Int {
        if (!ensureLoaded()) return -1
        return try {
            nativePcmTapDrainOp(callId, BaresipTapStats.nativeDirection(direction), out, maxSamples)
        } catch (_: UnsatisfiedLinkError) {
            -1
        }
    }

    override fun rate(callId: String, direction: PcmTapDirection): Int {
        if (!ensureLoaded()) return 0
        return try {
            nativePcmTapRateOp(callId, BaresipTapStats.nativeDirection(direction))
        } catch (_: UnsatisfiedLinkError) {
            0
        }
    }

    override fun stats(callId: String): LongArray? {
        if (!ensureLoaded()) return null
        val out = LongArray(BaresipTapStats.TOTAL_SLOTS)
        return try {
            if (nativePcmTapStatsOp(callId, out)) out else null
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    override fun consumeGap(callId: String, direction: PcmTapDirection): Long {
        if (!ensureLoaded()) return 0
        return try {
            val gap = nativePcmTapConsumeGapOp(callId, BaresipTapStats.nativeDirection(direction))
            if (gap > 0) gap else 0
        } catch (_: UnsatisfiedLinkError) {
            0
        }
    }

    override fun setMuted(callId: String, muted: Boolean): Int {
        if (!ensureLoaded()) return ERROR_LIBRARY_UNAVAILABLE
        return try {
            nativePcmTapSetMutedOp(callId, muted)
        } catch (_: UnsatisfiedLinkError) {
            ERROR_LIBRARY_UNAVAILABLE
        }
    }

    override fun setPaused(callId: String, paused: Boolean): Int {
        if (!ensureLoaded()) return ERROR_LIBRARY_UNAVAILABLE
        return try {
            nativePcmTapSetPausedOp(callId, paused)
        } catch (_: UnsatisfiedLinkError) {
            ERROR_LIBRARY_UNAVAILABLE
        }
    }

    // JNI entry points exported by the pinned shim (jni_baresip_shim.c).
    private external fun nativePcmTapEnableOp(callId: String, enabled: Boolean): Int
    private external fun nativePcmTapDrainOp(callId: String, direction: Int, out: ShortArray, maxSamples: Int): Int
    private external fun nativePcmTapRateOp(callId: String, direction: Int): Int
    private external fun nativePcmTapStatsOp(callId: String, out: LongArray): Boolean
    private external fun nativePcmTapConsumeGapOp(callId: String, direction: Int): Long
    private external fun nativePcmTapSetMutedOp(callId: String, muted: Boolean): Int
    private external fun nativePcmTapSetPausedOp(callId: String, paused: Boolean): Int

    companion object {
        const val LIBRARY_NAME = "baresip"

        /** The shim was not loaded/reachable: no tap this call. */
        const val ERROR_LIBRARY_UNAVAILABLE = -1
    }
}

/**
 * One pull thread per call: polls the native NEAR/FAR rings and feeds the
 * sink.
 *
 * The thread is the only producer into the sink for this call. It never runs
 * on a baresip audio thread; the audio hooks only write the native rings.
 * [stop] is idempotent, performs one final drain after the loop stopped and
 * then disables the native tap (which releases the shim's registry ref).
 */
internal class PcmTapDrainer(
    private val callKey: String,
    private val nativeCallId: String,
    private val sink: PcmTapSink,
    private val bridge: BaresipTapBridge,
    private val pollMs: Long = POLL_MS,
    private val statsLogMs: Long = STATS_LOG_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val running = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)

    /**
     * K3: after a mute/pause transition the drain discards the ring until a
     * clean pass, so audio captured before the native gate closed can never
     * be forwarded after the queue gate opens again. Discarding only ends when
     * the requested state is no longer muted/paused AND the ring is empty.
     */
    private val discardMode = java.util.concurrent.atomic.AtomicBoolean(false)
    private val requestedMuted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val requestedPaused = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var thread: Thread? = null

    private val scratch = ShortArray(DRAIN_SAMPLES)
    private val stats = LongArray(BaresipTapStats.TOTAL_SLOTS)

    /** Applies a mic-mute transition to the capture-time native gate (K3). */
    fun setNearMuted(muted: Boolean) {
        requestedMuted.set(muted)
        if (muted) discardMode.set(true)
        bridge.setMuted(nativeCallId, muted)
    }

    /** Applies a hold transition to the capture-time native gate (K3). */
    fun setPaused(paused: Boolean) {
        requestedPaused.set(paused)
        if (paused) discardMode.set(true)
        bridge.setPaused(nativeCallId, paused)
    }

    fun start() {
        if (stopped.get() || !running.compareAndSet(false, true)) return
        val previous = thread
        if (previous != null && previous.isAlive) {
            // K8 fence: the old consumer is stuck in a sink call - never run
            // a second one on the same ring.
            running.set(false)
            return
        }
        val t = Thread({ loop() }, "baresip-tap-$callKey")
        t.isDaemon = true
        thread = t
        t.start()
    }

    /**
     * True when the drainer was stopped but its consumer thread outlived the
     * join (stuck in a sink call): no new consumer may start (K8). A thread
     * that is alive during normal operation is NOT fenced.
     */
    fun isFenced(): Boolean = stopped.get() && thread?.isAlive == true

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        running.set(false)
        val t = thread
        if (t != null) {
            t.interrupt()
            try {
                t.join(STOP_JOIN_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            // Final pull only when the loop thread is really gone: drainOnce
            // shares its scratch buffer with the loop. A thread that outlived
            // the join is stuck in a sink call; the tap is disabled below and
            // its next drain attempt sees the closed call. The reference is
            // KEPT until it dies, so start() can refuse a second consumer.
            if (!t.isAlive) {
                drainOnce()
                thread = null
            }
        } else {
            drainOnce()
        }
        // Exactly once, also when the loop already stopped itself (unknown
        // call / consumer failure): the shim's registry ref is released here.
        bridge.enable(nativeCallId, false)
    }

    private fun loop() {
        var lastStatsMs = nowMs()
        try {
            while (running.get()) {
                val got = drainOnce()
                val now = nowMs()
                if (now - lastStatsMs >= statsLogMs) {
                    lastStatsMs = now
                    logStats()
                }
                if (got == 0) {
                    try {
                        Thread.sleep(pollMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        } catch (_: RuntimeException) {
            // A failing sink or bridge must end the tap, never the app: the
            // call keeps running without captions.
            running.set(false)
            runCatching { android.util.Log.w(TAG, "tap drain stopped: consumer failure") }
        }
    }

    /** Pulls both directions once; returns the number of samples forwarded. */
    private fun drainOnce(): Int {
        var got = 0
        for (direction in PcmTapDirection.entries) {
            got += drainLeg(direction)
        }
        return got
    }

    /**
     * Drains one leg in stream order: [pre-gap backlog -> GAP -> post-gap].
     * The native drain is gap-clamped, so a post-gap frame is never delivered
     * before its gap (K4); the rate is read BEFORE the pop (K17) so a
     * renegotiation cannot mis-tag the copied chunk.
     */
    private fun drainLeg(direction: PcmTapDirection): Int {
        var got = 0
        var rounds = 0
        while (rounds++ < MAX_DRAIN_ROUNDS) {
            val rate = bridge.rate(nativeCallId, direction).takeIf { it > 0 } ?: FALLBACK_RATE_HZ
            val n = bridge.drain(nativeCallId, direction, scratch, scratch.size)
            if (n < 0) {
                // Unknown call (torn down): stop pulling, nothing to log in.
                running.set(false)
                return got
            }
            if (n == 0) {
                val gap = bridge.consumeGap(nativeCallId, direction)
                if (gap > 0) {
                    if (!discardMode.get()) sink.tapGap(callKey, direction, gap, rate)
                    continue // post-gap audio may follow
                }
                if (discardMode.get() &&
                    !requestedMuted.get() &&
                    !requestedPaused.get()
                ) {
                    // Clean pass after a transition: the ring holds nothing
                    // captured before the native gate closed. Resume.
                    discardMode.set(false)
                }
                break
            }
            if (!discardMode.get()) {
                sink.onPcmFrames(callKey, direction, scratch.copyOf(n), rate)
                got += n
            }
        }
        return got
    }

    /** Category-only counters (no call id, no sample content, no text). */
    private fun logStats() {
        val raw = bridge.stats(nativeCallId) ?: return
        if (raw.size < BaresipTapStats.TOTAL_SLOTS) return
        raw.copyInto(stats)
        fun leg(direction: PcmTapDirection): String {
            fun value(field: Int) = stats[BaresipTapStats.slot(direction, field)]
            return "${direction.name.lowercase()}" +
                "[rate=${value(BaresipTapStats.RATE)}" +
                " enq=${value(BaresipTapStats.ENQUEUED)}" +
                " drop=${value(BaresipTapStats.DROPPED)}" +
                " ovf=${value(BaresipTapStats.OVERFLOWS)}" +
                " rej=${value(BaresipTapStats.REJECTED)}]"
        }
        runCatching {
            android.util.Log.d(TAG, "pcmtap ${leg(PcmTapDirection.NEAR)} ${leg(PcmTapDirection.FAR)}")
        }
    }

    private companion object {
        const val TAG = "BaresipTap"
        const val POLL_MS = 10L
        const val STATS_LOG_MS = 5000L
        const val STOP_JOIN_MS = 1000L
        const val DRAIN_SAMPLES = 2048
        /** Bounds one drain pass: 64 x 2048 = 128k samples, far beyond any ring. */
        const val MAX_DRAIN_ROUNDS = 64

        /** Only when the native hook has not recorded a rate yet. */
        const val FALLBACK_RATE_HZ = 8000
    }
}

/**
 * [BaresipNativePort] decorator that wires the PCM tap pull side.
 *
 * [startPcmTap] enables the native filter for the call and starts one
 * [PcmTapDrainer]; [stopPcmTap] stops and disables it. A port whose bridge has
 * no native entry points reports false, which the engine surfaces as
 * "unsupported" - never a fabricated success. Everything else delegates.
 */
class NativeBaresipTapPort internal constructor(
    private val delegate: BaresipNativePort,
    private val bridgeFactory: () -> BaresipTapBridge = { JniBaresipTapBridge() },
) : BaresipNativePort by delegate {

    private var bridge: BaresipTapBridge? = null
    private val drainers = ConcurrentHashMap<String, PcmTapDrainer>()

    override fun startPcmTap(callKey: String, nativeCallId: String, sink: PcmTapSink): Boolean {
        drainers[callKey]?.let { existing ->
            // Fenced (a stuck consumer of the old call still runs): refuse.
            return !existing.isFenced()
        }
        val activeBridge = bridge ?: bridgeFactory().also { bridge = it }
        if (activeBridge.enable(nativeCallId, true) != 0) return false
        val drainer = PcmTapDrainer(callKey, nativeCallId, sink, activeBridge)
        drainers[callKey] = drainer
        drainer.start()
        return true
    }

    override fun stopPcmTap(callKey: String) {
        val drainer = drainers[callKey] ?: return
        drainer.stop()
        // Keep a fenced entry so a restart cannot become a second consumer.
        if (!drainer.isFenced()) drainers.remove(callKey)
    }

    override fun setPcmTapMuted(callKey: String, muted: Boolean) {
        drainers[callKey]?.setNearMuted(muted)
    }

    override fun setPcmTapPaused(callKey: String, paused: Boolean) {
        drainers[callKey]?.setPaused(paused)
    }

    /** Stops every drain before the native shim goes away. */
    override fun shutdown() {
        drainers.keys.toList().forEach { stopPcmTap(it) }
        delegate.shutdown()
    }

    /** Live drainer count (tests/diagnostics only). */
    internal fun activeDrainers(): Int = drainers.size
}
