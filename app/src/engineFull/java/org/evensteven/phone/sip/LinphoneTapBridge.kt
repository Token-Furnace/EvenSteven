package org.evensteven.phone.sip

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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
    private val tap: TapNative,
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
     * (>= 0) or a negative reason: -1 no stream, -2 no EC slot (hardware AEC),
     * -3 EC slot is not the tap, -4 slot unavailable, -5 ABI unsupported.
     */
    fun bind(callPtr: Long, callKey: String): Int {
        bindings[callKey]?.let { return it.slot }
        val slot = tap.bind(callPtr, callKey)
        if (slot >= 0) {
            bindings[callKey] = Binding(slot, tap.generation(slot))
            maybeStartDrain()
        }
        return slot
    }

    fun unbind(callKey: String) {
        bindings.remove(callKey)
        tap.unbind(callKey)
        maybeStopDrain()
    }

    fun isBound(callKey: String): Boolean = bindings.containsKey(callKey)

    fun setPaused(callKey: String, paused: Boolean) {
        val binding = bindings[callKey] ?: return
        tap.setPaused(binding.slot, binding.generation, paused)
    }

    /** Mic mute is global in the SDK (`core.setMicEnabled`), so gate every leg. */
    fun setNearMuted(muted: Boolean) {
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
            if (drainThread != null) return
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
            // Join briefly so a new attach can never run two consumers on the
            // same rings: the native side tolerates it, the sink routing does not.
            drainThread?.interrupt()
            drainThread?.join(JOIN_TIMEOUT_MS)
            drainThread = null
        }
    }

    private fun drainLoop() {
        val buffer = ShortArray(DRAIN_BUFFER_SAMPLES)
        var lastStatsAt = 0L
        while (running.get()) {
            val delivered = drainOnce(buffer)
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
            val rate = tap.rate(binding.slot, binding.generation)
            for (direction in PcmTapDirection.entries) {
                val dir = nativeDirection(direction)
                // Report a seam drop BEFORE the surviving frames: the ring
                // dropped the oldest samples, so this is the gap boundary and
                // the decoder must reset before decoding post-gap audio.
                val dropped = tap.takeDropped(binding.slot, binding.generation, dir)
                if (dropped > 0) {
                    sink.tapDropped(
                        callKey,
                        direction,
                        dropped,
                        if (rate > 0) rate else FALLBACK_RATE_HZ,
                    )
                }
                val count = tap.drain(binding.slot, binding.generation, dir, buffer)
                if (count > 0) {
                    sink.onPcmFrames(
                        callKey,
                        direction,
                        buffer.copyOf(count),
                        if (rate > 0) rate else FALLBACK_RATE_HZ,
                    )
                    delivered++
                }
            }
        }
        return delivered
    }

    /** The narrow native surface; the real one is [LinphoneTapNative], tests fake it. */
    internal interface TapNative {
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
    }

    companion object {
        const val FILTER_NAME = "EvenStevenTap"
        const val STOCK_EC_NAME = "MSWebRTCAEC"
        const val STATS_FIELDS = 9
        internal const val DRAIN_BUFFER_SAMPLES = 2048
        internal const val POLL_INTERVAL_MS = 10L
        internal const val STATS_INTERVAL_MS = 5000L
        internal const val JOIN_TIMEOUT_MS = 200L

        /**
         * The sample rate the SDK last set on the EC filter. The filter only
         * runs inside a call, where the SDK always set it; 8 kHz is the
         * conservative floor for the (unexpected) unknown case.
         */
        internal const val FALLBACK_RATE_HZ = 8000

        internal fun nativeDirection(direction: PcmTapDirection): Int =
            if (direction == PcmTapDirection.NEAR) 0 else 1

        /**
         * Creates a bridge when the native tap library is present in this
         * build and the filter registers on [corePtr]'s factory; null
         * otherwise (callers keep the stock behavior).
         */
        fun create(corePtr: Long, logger: (String) -> Unit = {}): LinphoneTapBridge? {
            if (!LinphoneTapNative.available) return null
            val native = LinphoneTapNative()
            if (!native.register(corePtr)) return null
            return LinphoneTapBridge(native, logger = logger)
        }
    }
}
