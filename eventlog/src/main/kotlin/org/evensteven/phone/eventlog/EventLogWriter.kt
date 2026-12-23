package org.evensteven.phone.eventlog

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Single-consumer writer: one coroutine drains [BoundedEventQueue] into the
 * DAO on a caller-provided single-thread dispatcher (the same pattern as
 * `EmbeddedTailscaleManager.newSingleThreadExecutor().asCoroutineDispatcher()`
 * - "single-threaded dispatcher serializes ... with zero races").
 *
 * Producers only enqueue: no database work ever happens on the call path.
 * Insert failures and prune failures are counted/logged through [diag], never
 * thrown back at producers.
 */
class EventLogWriter(
    private val dao: EventLogDao,
    private val retention: RetentionPruner,
    scope: CoroutineScope,
    private val nowWallMs: () -> Long = System::currentTimeMillis,
    private val diag: (String) -> Unit = {},
) {
    private val queue = BoundedEventQueue<EventLogRow>(EventLogLimits.WRITE_QUEUE_CAPACITY)
    private val overflow = MutableStateFlow(0L)

    /** Dropped-event count, surfaced in-app diagnostics. */
    val overflowCount: StateFlow<Long> = overflow.asStateFlow()

    init {
        scope.launch {
            while (true) {
                val row = queue.receiveCatching() ?: break
                try {
                    dao.insert(row)
                    // Prune after the insert batch; the pruner swallows its own
                    // failures, the insert failure is caught here.
                    retention.prune(nowWallMs())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    diag("eventlog: write failed (${e.javaClass.simpleName})")
                }
            }
        }
    }

    /** Non-blocking enqueue; false means dropped (queue closed or full). */
    fun offer(row: EventLogRow): Boolean {
        val accepted = queue.offer(row)
        if (!accepted) overflow.value = queue.overflowCount
        return accepted
    }

    fun close() {
        queue.close()
    }
}
