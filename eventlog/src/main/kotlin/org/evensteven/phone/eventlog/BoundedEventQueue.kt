package org.evensteven.phone.eventlog

import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded producer queue with the #851 drop policy.
 *
 * **Drop-newest** (Steve/plan decision): when the queue is full, the event
 * being offered is dropped and counted; everything already queued is kept
 * and delivered in order. The alternative (drop-oldest) would silently
 * discard the beginning of a call's event sequence, which is exactly the
 * part diagnostics need.
 *
 * [capacity] is explicit ([EventLogLimits.WRITE_QUEUE_CAPACITY] in
 * production); the overflow counter is monotonic and never blocks. Enqueue is
 * `trySend`, never a suspending `send`: a full queue returns immediately
 * (unlike a default SUSPEND channel, whose `send` would suspend the caller).
 */
class BoundedEventQueue<T>(val capacity: Int) {
    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    private val channel = Channel<T>(capacity)
    private val overflow = AtomicLong(0)

    /** Number of events dropped because the queue was full. */
    val overflowCount: Long get() = overflow.get()

    /** Non-blocking enqueue. Returns false when the event was dropped. */
    fun offer(item: T): Boolean {
        val result = channel.trySend(item)
        return when {
            result.isSuccess -> true
            // A closed queue is not an overflow: shutdown drops are not counted.
            result.isClosed -> false
            else -> {
                overflow.incrementAndGet()
                false
            }
        }
    }

    /** Suspends until an item is available; throws if the queue is closed and empty. */
    suspend fun receive(): T = channel.receive()

    /** Returns the next item, or null once the queue is closed and drained. */
    suspend fun receiveCatching(): T? = channel.receiveCatching().getOrNull()

    fun close() {
        channel.close()
    }
}
