package org.evensteven.phone.messaging.attachwarn

import java.time.LocalDate

/**
 * PROVIDER-REJECT slice D trigger precision (#757 TRIGGER PRECISION + TIER CORRECTION):
 * the warning decision. FAILS always warns (opt-out NEVER auto-suppresses it); UNRELIABLE
 * warns unless the per-type opt-out is set; WORKS / INCONCLUSIVE and no-match rows change
 * nothing (zero behavior change).
 */
fun warnDecision(
    table: AttachResultsTable,
    providerId: String,
    routeId: String,
    canonical: String,
    sizeBytes: Long,
    optedOut: (String, String, String) -> Boolean
): AttachRow? {
    val row = lookupRow(table, providerId, routeId, canonical, sizeBytes) ?: return null
    return when (row.tier) {
        AttachTier.FAILS -> row
        AttachTier.UNRELIABLE -> if (optedOut(providerId, canonical, attachwarnRowStamp(row))) null else row
        else -> null
    }
}

/** Stale-row wording: results older than the table's stale window show "not recently tested". */
fun rowStale(table: AttachResultsTable, row: AttachRow, today: String): Boolean {
    val tested = runCatching { LocalDate.parse(row.lastTested ?: return false) }.getOrNull() ?: return false
    val now = runCatching { LocalDate.parse(today) }.getOrNull() ?: return false
    return java.time.temporal.ChronoUnit.DAYS.between(tested, now) > table.staleDays
}
