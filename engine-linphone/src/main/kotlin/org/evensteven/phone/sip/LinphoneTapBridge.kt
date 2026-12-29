package org.evensteven.phone.sip

import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.TimeUnit

/**
 * #834 Linphone engine PCM tap: routes the native tap rings of a call to the
 * engine-neutral [PcmTapSink].
 *
 * The native side (app/src/main/cpp, engineFull only) installs a
 * mediastreamer2 filter in the software echo-canceller slot and tags the
 * filter instance of a call with a slot. This class owns the drain thread
 * that copies the per-leg rings into [PcmTapSink] callbacks - the audio
 * thread never calls into the JVM.
 *
 * Everything is fail-closed: without the native library, without the filter
 * registration, or when the call's echo-canceller slot is not the tap, no
 * frames are delivered and the engine keeps running unchanged.
 */
internal class LinphoneTapBridge(
    private val tap: PcmTapNative,
    /** False in unit tests so only the test thread drains. */
    private val autoStartDrain: Boolean = true,
    /** Category-only diagnostics (counters, no call identity, no content). */
    private val logger: (String) -> Unit = {},
) {

    /** One bound native slot for a call. [generation] guards against slot reuse. */
    private data class Binding(val slot: Int, val generation: Int)

    private val bindings = ConcurrentHashMap<String, Binding>()
    private val sinks = ConcurrentHashMap<String, PcmTapSink>()
    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null
    private var previousEchoCancellerName: String? = null

    /** Serializes drain passes: the drain thread and a final drain share it. */
    private val drainLock = ReentrantLock()

    @Volatile
    private var nearMuted = false

    /** Set on mute; cleared only by a clean drain pass after unmute (K3). */
    private val discardUntilClean = AtomicBoolean(false)

    /** Installs the tap filter name; remember the previous name for restore. */
    fun enable(): Boolean {
        if (previousEchoCancellerName == null) previousEchoCancellerName = tap.echoCancellerName()
        tap.setEchoCancellerName(FILTER_NAME)
        return true
    }

    /**
     * Restores the echo-canceller name (never null: the SDK factory default
     * is [STOCK_EC_NAME]) and drops every binding.
     */
    fun disable() {
        tap.setEchoCancellerName(previousEchoCancellerName ?: STOCK_EC_NAME)
        previousEchoCancellerName = null
        for (key in bindings.keys) unbind(key)
        maybeStopDrain()
        tap.reset()
    }

    fun attachSink(callKey: String, sink: PcmTapSink) {
        sinks[callKey] = sink
        maybeStartDrain()
    }

    fun detachSink(callKey: String) {
        sinks.remove(callKey)
        maybeStopDrain()
    }

    /**
     * Tags the tap filter of [callPtr] with [callKey]. Returns the native slot
     * (>= 0) or a negative reason: -1 no stream, -2 no EC slot (hardware AEC,
     * no splice possible), -3 EC slot is not the tap, -4 slot unavailable,
     * -5 ABI unsupported, -6 stream not running, -7 no splice (graph shape not
     * usable for the hardware-AEC fallback).
     *
     * Always goes to the native side: the SDK recreates the AudioStream (and
     * with it the EvenStevenTap filter instance) on stream stop/recreate, so
     * a cached binding for the callKey would silently keep a dead filter
     * (K6). The native bind is idempotent per call and rebinds the CURRENT
     * EC instance.
     */
    fun bind(callPtr: Long, callKey: String): Int {
        val slot = tap.bind(callPtr, callKey)
        if (slot >= 0) {
            bindings[callKey] = Binding(slot, tap.generation(slot))
            maybeStartDrain()
        } else {
            // Fail closed: never report stats/gaps for a filter we no longer own.
            bindings.remove(callKey)
        }
        return slot
    }

    fun unbind(callKey: String) {
        val binding = bindings.remove(callKey) ?: return
        finalDrain(callKey, binding)
        tap.unbind(callKey)
        maybeStopDrain()
    }

    fun isBound(callKey: String): Boolean = bindings.containsKey(callKey)

    fun setPaused(callKey: String, paused: Boolean) {
        val binding = bindings[callKey] ?: return
        tap.setPaused(binding.slot, binding.generation, paused)
    }

    /**
     * Mic mute is global in the SDK (`core.setMicEnabled`), so gate every leg.
     * K3: on mute the drain also discards until a clean pass, so audio staged
     * before the native gate closed can never be forwarded after unmute.
     */
    fun setNearMuted(muted: Boolean) {
        nearMuted = muted
        if (muted) discardUntilClean.set(true)
        for (binding in bindings.values) tap.setNearMuted(binding.slot, binding.generation, muted)
    }

    fun forceSoftwareEc(callPtr: Long): Int = tap.forceSoftwareEc(callPtr)

    /** [nearEnqueued, nearDelivered, nearFill, farEnqueued, farDelivered, farFill, rate, active, generation] */
    fun stats(callKey: String): LongArray? {
        val binding = bindings[callKey] ?: return null
        val out = LongArray(STATS_FIELDS)
        tap.stats(binding.slot, out)
        return out
    }

    // ------------------------------------------------------------------
    // Drain thread
    // ------------------------------------------------------------------

    private fun maybeStartDrain() {
        if (!autoStartDrain) return
        if (bindings.isEmpty() || sinks.isEmpty()) return
        synchronized(running) {
            val existing = drainThread
            if (existing != null && existing.isAlive) return
            drainThread = null
            running.set(true)
            drainThread = Thread({ drainLoop() }, "linphone-tap-drain").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun maybeStopDrain() {
        synchronized(running) {
            if (!bindings.isEmpty() && !sinks.isEmpty()) return
            running.set(false)
            val t = drainThread ?: return
            t.interrupt()
            try {
                t.join(JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (t.isAlive) {
                // A stuck sink callback still owns the rings: never start a
                // second consumer. A later attach retries once it died (K8).
                logger("tap drain stop timed out category=fence")
                return
            }
            drainThread = null
        }
    }

    private fun drainLoop() {
        val buffer = ShortArray(DRAIN_BUFFER_SAMPLES)
        var lastStatsAt = 0L
        while (running.get()) {
            var delivered = 0
            if (drainLock.tryLock()) {
                try {
                    if (running.get()) delivered = drainOnce(buffer)
                } finally {
                    drainLock.unlock()
                }
            }
            val now = System.nanoTime() / 1_000_000L
            if (now - lastStatsAt >= STATS_INTERVAL_MS) {
                lastStatsAt = now
                logStats()
            }
            if (delivered == 0) {
                try {
                    Thread.sleep(POLL_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    if (!running.get()) return
                }
            }
        }
    }

    /** One category-only line: per-leg counters, never the callKey. */
    private fun logStats() {
        val summary = StringBuilder("tap stats")
        for (binding in bindings.values) {
            val out = LongArray(STATS_FIELDS)
            tap.stats(binding.slot, out)
            summary.append(" nearEnq=").append(out[0])
                .append(" farEnq=").append(out[3])
                .append(" nearFill=").append(out[2])
                .append(" farFill=").append(out[5])
                .append(" rate=").append(out[6])
        }
        logger(summary.toString())
    }

    /** One drain pass; returns the number of sink callbacks delivered. */
    internal fun drainOnce(buffer: ShortArray): Int {
        var delivered = 0
        for ((callKey, binding) in bindings) {
            val sink = sinks[callKey] ?: continue
            for (direction in PcmTapDirection.entries) {
                delivered += drainLeg(callKey, binding, direction, buffer, sink)
            }
        }
        return delivered
    }

    /**
     * Drains one leg in stream order: [pre-gap backlog -> GAP -> post-gap].
     * The native drain is gap-clamped, so a post-gap frame can never be
     * delivered before its gap (K2).
     */
    private fun drainLeg(
        callKey: String,
        binding: Binding,
        direction: PcmTapDirection,
        buffer: ShortArray,
        sink: PcmTapSink,
    ): Int {
        var delivered = 0
        val dir = nativeDirection(direction)
        val rate = tap.rate(binding.slot, binding.generation)
        val rateHz = if (rate > 0) rate else FALLBACK_RATE_HZ
        var rounds = 0
        while (rounds++ < MAX_DRAIN_ROUNDS) {
            val discarding = discardUntilClean.get()
            val count = tap.drain(binding.slot, binding.generation, dir, buffer)
            if (count > 0) {
                if (!discarding) {
                    sink.onPcmFrames(callKey, direction, buffer.copyOf(count), rateHz)
                    delivered++
                }
                continue
            }
            val dropped = tap.takeDropped(binding.slot, binding.generation, dir)
            if (dropped > 0) {
                if (!discarding) sink.tapDropped(callKey, direction, dropped, rateHz)
                // Post-gap audio may follow; keep draining.
                continue
            }
            if (discarding && !nearMuted) {
                // Clean pass after unmute: nothing captured before the native
                // gate closed is left in the ring. Resume forwarding.
                discardUntilClean.set(false)
            }
            break
        }
        return delivered
    }

    /**
     * Bounded final pull at unbind: delivers the staged tail and turns a
     * staged overflow into a gap instead of letting a reset discard it (K10).
     * Runs under [drainLock] so it can never be a second consumer.
     */
    private fun finalDrain(callKey: String, binding: Binding) {
        val buffer = ShortArray(DRAIN_BUFFER_SAMPLES)
        val locked = try {
            drainLock.tryLock(JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!locked) {
            // A stuck consumer still owns the rings: skip the final drain
            // rather than run two consumers (K8/K10 residual, logged).
            logger("tap final drain fenced category=stop-timeout")
            return
        }
        try {
            val sink = sinks[callKey] ?: return
            for (direction in PcmTapDirection.entries) {
                drainLeg(callKey, binding, direction, buffer, sink)
            }
        } finally {
            drainLock.unlock()
        }
    }

    companion object {
        const val FILTER_NAME = "EvenStevenTap"
        const val STOCK_EC_NAME = "MSWebRTCAEC"
        const val STATS_FIELDS = 9
        internal const val DRAIN_BUFFER_SAMPLES = 2048
        internal const val POLL_INTERVAL_MS = 10L
        internal const val STATS_INTERVAL_MS = 5000L
        internal const val JOIN_TIMEOUT_MS = 200L
        internal const val MAX_DRAIN_ROUNDS = 64

        /**
         * The sample rate the SDK last set on the EC filter. The filter only
         * runs inside a call, where the SDK always set it; 8 kHz is the
         * conservative floor for the (unexpected) unknown case.
         */
        internal const val FALLBACK_RATE_HZ = 8000

        internal fun nativeDirection(direction: PcmTapDirection): Int =
            if (direction == PcmTapDirection.NEAR) 0 else 1

        /**
         * Creates a bridge when the host app provides a native tap
         * implementation (ServiceLoader, #813 boundary: the JNI library
         * belongs to the app, this module never loads native code) and the
         * filter registers on [corePtr]'s factory; null otherwise (callers
         * keep the stock behavior).
         */
        fun create(corePtr: Long, logger: (String) -> Unit = {}): LinphoneTapBridge? {
            val native = ServiceLoader.load(PcmTapNativeFactory::class.java)
                .firstOrNull()?.create() ?: return null
            if (!native.register(corePtr)) return null
            return LinphoneTapBridge(native, logger = logger)
        }
    }
}

/**
 * #834: the narrow native surface of the Linphone PCM tap. The implementation
 * lives in the app (JNI to the app-owned `libevensteven_tap.so`), because
 * :engine-linphone never loads native code (#813 boundary). Tests fake it.
 */
interface PcmTapNative {
    /** Keep playback independent of microphone restarts without enabling a tap. */
    fun installRouteAec(corePtr: Long): Boolean = false

    fun register(corePtr: Long): Boolean
    fun setEchoCancellerName(name: String)
    fun echoCancellerName(): String?
    fun bind(callPtr: Long, callKey: String): Int
    fun unbind(callKey: String)
    fun drain(slot: Int, generation: Int, direction: Int, out: ShortArray): Int
    fun takeDropped(slot: Int, generation: Int, direction: Int): Long
    fun rate(slot: Int, generation: Int): Int
    fun generation(slot: Int): Int
    fun setPaused(slot: Int, generation: Int, paused: Boolean)
    fun setNearMuted(slot: Int, generation: Int, muted: Boolean)
    fun stats(slot: Int, out: LongArray)
    fun forceSoftwareEc(callPtr: Long): Int
    fun reset()

    /**
     * #819: from now on answer a lost picture of this call's running video with
     * an RTCP PLI, when the peer negotiated no RTCP feedback. Call it again for
     * every new video stream. Works without [register].
     * @return one of the KEY_FRAME_* codes.
     */
    fun armKeyFrameRequests(callPtr: Long): Int = KEY_FRAME_UNAVAILABLE

    /**
     * #819: send a key frame of our own video now, when the peer negotiated no
     * RTCP feedback and so may have no way to ask for one.
     */
    fun sendKeyFrame(callPtr: Long): Int = KEY_FRAME_UNAVAILABLE

    /**
     * #819: stop answering RTCP PLI key-frame requests for this call's video.
     * Called at call end so the decoder callback's native pointer cannot dangle.
     * Default no-op keeps engine-free builds and test fakes compiling.
     */
    fun unarmKeyFrameRequests(callPtr: Long) {}

    companion object {
        const val KEY_FRAME_ARMED = 1
        /** The peer negotiated RTCP feedback: the SDK does it by itself. */
        const val KEY_FRAME_NEGOTIATED = 0
        const val KEY_FRAME_NO_STREAM = -1
        const val KEY_FRAME_UNAVAILABLE = -2
    }
}

/**
 * #834: host-app registration for the native tap, discovered by
 * [LinphoneTapBridge.create] via [java.util.ServiceLoader]. The app registers
 * it in `app/src/engineFull/resources/META-INF/services`; a build without the
 * native library simply has no implementation (tap stays off, stock EC).
 */
interface PcmTapNativeFactory {
    /** A usable native implementation, or null when the library is absent. */
    fun create(): PcmTapNative?
}
