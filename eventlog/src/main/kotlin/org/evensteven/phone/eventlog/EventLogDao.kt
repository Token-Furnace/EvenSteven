package org.evensteven.phone.eventlog

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

/**
 * The only DAO of the shared #851 log. Producers never add tables or
 * queries here without sip-core review (foundation ownership).
 */
@Dao
interface EventLogDao {
    @Insert
    suspend fun insert(row: EventLogRow): Long

    /** Single-event lookup used by the Recents call card (#846) and #833 surfaces. */
    @Query("SELECT * FROM event_log WHERE call_id = :callId ORDER BY id DESC LIMIT 1")
    suspend fun latestForCall(callId: String): EventLogRow?

    /** Export/debug read, oldest first so the export is chronological. */
    @Query("SELECT * FROM event_log ORDER BY id ASC")
    suspend fun all(): List<EventLogRow>

    @Query("SELECT COUNT(*) FROM event_log")
    suspend fun count(): Long

    /**
     * Age prune, one bounded batch per statement. The subquery walks the
     * `ts_wall_ms` index, the outer delete by primary key (no sorter).
     */
    @Query(
        "DELETE FROM event_log WHERE id IN " +
            "(SELECT id FROM event_log WHERE ts_wall_ms < :cutoffMs ORDER BY id ASC LIMIT :batch)"
    )
    suspend fun deleteOlderThan(cutoffMs: Long, batch: Int): Int

    /** Size prune, oldest-first by id (a rowid/PK walk, no secondary index). */
    @Query(
        "DELETE FROM event_log WHERE id IN " +
            "(SELECT id FROM event_log ORDER BY id ASC LIMIT :batch)"
    )
    suspend fun deleteOldest(batch: Int): Int
}
