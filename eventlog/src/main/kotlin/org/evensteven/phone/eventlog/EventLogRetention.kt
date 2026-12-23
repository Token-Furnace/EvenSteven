package org.evensteven.phone.eventlog

/**
 * Storage operations the pruner needs; [EventLogDao] is adapted to it in
 * [EventLog], and tests use an in-memory fake.
 */
interface RetentionStore {
    suspend fun deleteOlderThan(cutoffMs: Long, batch: Int): Int
    suspend fun deleteOldest(batch: Int): Int
}

/** Pure retention arithmetic (unit-tested). */
object RetentionPolicy {
    /** Rows with `ts_wall_ms` strictly before this are expired. */
    fun cutoff(nowMs: Long, maxAgeMs: Long = EventLogLimits.MAX_AGE_MS): Long = nowMs - maxAgeMs

    fun isExpired(
        tsWallMs: Long,
        nowMs: Long,
        maxAgeMs: Long = EventLogLimits.MAX_AGE_MS,
    ): Boolean = tsWallMs < cutoff(nowMs, maxAgeMs)

    /** Combined size limit: database file + `-wal` file (Steve's decision). */
    fun overSizeLimit(
        dbBytes: Long,
        walBytes: Long,
        maxBytes: Long = EventLogLimits.MAX_TOTAL_BYTES,
    ): Boolean = overLimit(dbBytes + walBytes, maxBytes)

    fun overLimit(totalBytes: Long, maxBytes: Long = EventLogLimits.MAX_TOTAL_BYTES): Boolean =
        totalBytes > maxBytes
}

/**
 * Age-then-size pruning. Runs on the writer thread only.
 *
 * - Age phase: delete expired rows in bounded batches until a batch is short.
 * - Size phase: while the file (DB + WAL, via [fileBytes]) is over the limit,
 *   delete the oldest rows by id and [checkpoint] after every batch so the
 *   measurement is meaningful (a WAL checkpoint truncates `-wal`; incremental
 *   vacuum returns freed pages to the file system).
 *
 * Every failure is reported through [diag] and swallowed: pruning must never
 * break a write or a call path. The loop also stops when the store is empty
 * (nothing left to delete) even if the file is still large - that state is
 * reported, not hidden, and avoids deleting forever on a file that cannot
 * shrink.
 */
class RetentionPruner(
    private val store: RetentionStore,
    private val fileBytes: () -> Long,
    private val checkpoint: suspend () -> Unit = {},
    private val diag: (String) -> Unit = {},
) {
    suspend fun prune(
        nowMs: Long,
        maxAgeMs: Long = EventLogLimits.MAX_AGE_MS,
        maxBytes: Long = EventLogLimits.MAX_TOTAL_BYTES,
        batch: Int = EventLogLimits.PRUNE_BATCH,
    ) {
        try {
            val cutoff = RetentionPolicy.cutoff(nowMs, maxAgeMs)
            while (true) {
                val deleted = store.deleteOlderThan(cutoff, batch)
                if (deleted < batch) break
            }
        } catch (e: Exception) {
            diag("eventlog: age prune failed (${e.javaClass.simpleName})")
        }

        try {
            while (RetentionPolicy.overLimit(fileBytes(), maxBytes)) {
                val deleted = store.deleteOldest(batch)
                if (deleted == 0) {
                    diag("eventlog: size prune stopped, store empty but file still over limit")
                    break
                }
                checkpoint()
            }
        } catch (e: Exception) {
            diag("eventlog: size prune failed (${e.javaClass.simpleName})")
        }
    }
}
