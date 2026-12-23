package org.evensteven.phone.data

import kotlin.math.abs
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.UnifiedCallRecord

/** One blocked call: how it came in, when it started and why it was blocked. */
internal data class ScreenedCall(val transport: String, val startedMs: Long, val reason: String)

/** Android logs a call with the start time it gave the screening service; allow for rounding. */
private const val MATCH_TOLERANCE_MS = 2_000L

/**
 * Adds the stored reason to blocked history rows. A blocked row without a match
 * (blocked by Android or by another app) keeps no reason; none is invented.
 */
internal fun withBlockReasons(
    records: List<UnifiedCallRecord>,
    screened: List<ScreenedCall>,
): List<UnifiedCallRecord> {
    if (screened.isEmpty()) return records
    return records.map { record ->
        if (record.direction != CallDirection.BLOCKED) return@map record
        val match = screened
            .filter { it.transport == record.transportType.name }
            .minByOrNull { abs(it.startedMs - record.timestampMs) }
            ?.takeIf { abs(it.startedMs - record.timestampMs) <= MATCH_TOLERANCE_MS }
        if (match == null) record else record.copy(blockReason = match.reason)
    }
}
