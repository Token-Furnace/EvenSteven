package org.evensteven.phone.push

import java.util.concurrent.atomic.AtomicInteger

/**
 * Track the last time a push host bound to receive wake events.
 *
 * Process-wide lifetime like [PushHostRegistry]; Android-free.
 * Timestamps are in the caller's monotonic domain (Android:
 * SystemClock.elapsedRealtime) so ages are immune to wall-clock jumps;
 * the push wake path compares them only against monotonic since-wake
 * durations. The push wake path reads it to report the distributor bind
 * age and to cap retries at the raise window when a bind exists.
 */
object PushBindState {

    @Volatile
    private var lastBindMs: Long = 0L

    private val bindCount = AtomicInteger(0)

    /**
     * Records a bind event at the given monotonic time.
     * Increments the bind count for metrics.
     */
    fun onBound(nowMs: Long) {
        lastBindMs = nowMs
        bindCount.incrementAndGet()
    }

    /**
     * Returns the last bind time in milliseconds.
     * Returns 0 if never bound.
     */
    fun lastBindMs(): Long = lastBindMs

    /**
     * Returns the total number of bind events.
     */
    fun bindCount(): Int = bindCount.get()

    /**
     * Returns the age of the last bind in milliseconds.
     * Returns null if never bound.
     * Result is clamped to >= 0.
     */
    fun lastBindAgeMs(nowMs: Long): Long? {
        val last = lastBindMs
        if (last == 0L) return null
        val age = nowMs - last
        return if (age < 0) 0L else age
    }

    /**
     * Clears all state; for tests and teardown only.
     */
    fun clear() {
        lastBindMs = 0L
        bindCount.set(0)
    }
}
