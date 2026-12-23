package org.evensteven.phone.data

import kotlin.math.abs
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.UnifiedCallRecord

/** One blocked or silenced call: how it came in, when it started and why. */
internal data class ScreenedCall(val transport: String, val startedMs: Long, val reason: String)

/** Android logs a call with the start time it gave the screening service; allow for rounding. */
private const val MATCH_TOLERANCE_MS = 2_000L

/** A silenced call is logged as missed; one refused after it reached the phone app, as rejected. */
private val SCREENED_DIRECTIONS = setOf(CallDirection.BLOCKED, CallDirection.MISSED, CallDirection.REJECTED)

/**
 * Adds each stored reason to the one history row it belongs to: the nearest in
 * time. A row without a match (blocked by Android or another app, or simply
 * missed) keeps no reason; none is invented.
 */
internal fun withBlockReasons(
    records: List<UnifiedCallRecord>,
    screened: List<ScreenedCall>,
): List<UnifiedCallRecord> {
    if (screened.isEmpty()) return records
    val candidates = records.withIndex().filter { it.value.direction in SCREENED_DIRECTIONS }
    val reasons = HashMap<Int, String>()
    for (call in screened) {
        candidates
            .filter { it.value.transportType.name == call.transport }
            .minByOrNull { abs(it.value.timestampMs - call.startedMs) }
            ?.takeIf { abs(it.value.timestampMs - call.startedMs) <= MATCH_TOLERANCE_MS }
            ?.let { reasons[it.index] = call.reason }
    }
    return records.mapIndexed { index, record -> reasons[index]?.let { record.copy(blockReason = it) } ?: record }
}
