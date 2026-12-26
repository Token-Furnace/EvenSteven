package org.evensteven.phone.ui

import org.evensteven.phone.data.SystemCallLogMapper
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallIdentityMatcher
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import java.time.Instant
import java.time.ZoneId

data class RecentCallGroup(val calls: List<UnifiedCallRecord>) {
    val head: UnifiedCallRecord get() = calls.first()
    val count: Int get() = calls.size
    val uniqueKey: String get() = head.uniqueKey
    val allKeys: List<String> get() = calls.map { it.uniqueKey }
}

fun recentCallIsMissed(record: UnifiedCallRecord): Boolean =
    record.direction == CallDirection.MISSED || record.outcome == CallOutcome.MISSED

/**
 * Groups adjacent recents (newest-first input) that represent the same logical
 * repeated call. Preserves order; only ADJACENT records may merge. When
 * [enabled] is false every record becomes its own group.
 */
fun groupConsecutiveRecents(
    logs: List<UnifiedCallRecord>,
    enabled: Boolean,
    zoneId: ZoneId = ZoneId.systemDefault()
): List<RecentCallGroup> {
    if (logs.isEmpty()) return emptyList()
    if (!enabled) return logs.map { RecentCallGroup(listOf(it)) }

    val result = mutableListOf<RecentCallGroup>()
    var current = mutableListOf(logs.first())
    for (i in 1 until logs.size) {
        val previous = current.first() // head = newest of current group
        val next = logs[i]
        if (canGroup(previous, next, zoneId)) {
            current.add(next)
        } else {
            result.add(RecentCallGroup(current.toList()))
            current = mutableListOf(next)
        }
    }
    result.add(RecentCallGroup(current.toList()))
    return result
}

private fun canGroup(
    a: UnifiedCallRecord,
    b: UnifiedCallRecord,
    zoneId: ZoneId
): Boolean {
    if (a.transportType != b.transportType) return false
    if (a.lineId != b.lineId) return false
    // Equal ids here means both null (legacy rows) or the same set id;
    // when both are null never merge across different line labels, so
    // distinct accounts/SIMs with blank ids stay separate.
    if (a.lineId == null && a.lineLabel != b.lineLabel) return false
    if (localDay(a.timestampMs, zoneId) != localDay(b.timestampMs, zoneId)) return false
    if (recentCallIsMissed(a) != recentCallIsMissed(b)) return false
    if (!sameIdentity(a, b)) return false
    // Sentinel numbers are never grouped (e.g. -1/-2/-3 withheld). Checked after
    // identity so the rule is absolute as specified.
    if (isSentinelNumber(a.remoteNumber) || isSentinelNumber(b.remoteNumber)) return false
    // Blank numbers never group by number; the only allowed case is the
    // CONTACT-name rule, which requires a non-blank name on both sides.
    if (a.remoteNumber.isBlank() || b.remoteNumber.isBlank()) {
        return isContactNameMatch(a, b)
    }
    return true
}

private fun sameIdentity(a: UnifiedCallRecord, b: UnifiedCallRecord): Boolean {
    if (CallIdentityMatcher.match(a.remoteNumber, b.remoteNumber)) return true
    return isContactNameMatch(a, b)
}

private fun isContactNameMatch(a: UnifiedCallRecord, b: UnifiedCallRecord): Boolean =
    a.nameSource == CallerNameSource.CONTACT &&
        b.nameSource == CallerNameSource.CONTACT &&
        a.remoteName.trim().isNotBlank() &&
        a.remoteName.trim() == b.remoteName.trim()

private fun isSentinelNumber(number: String): Boolean =
    SystemCallLogMapper.isHiddenNumber(number)

private fun localDay(timestampMs: Long, zoneId: ZoneId) =
    Instant.ofEpochMilli(timestampMs).atZone(zoneId).toLocalDate()
