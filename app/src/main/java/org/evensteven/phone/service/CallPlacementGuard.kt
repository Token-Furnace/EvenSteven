package org.evensteven.phone.service

/** Pure double-tap dedupe and pending-SIP expiry checks for call placement. */
object CallPlacementGuard {
    const val DEDUPE_WINDOW_MS = 800L
    const val PENDING_EXPIRY_MS = 10000L

    fun dedupeKey(rawNumber: String, requestedLineStorageKey: String?, withVideo: Boolean): String =
        "${rawNumber.trim()}|${requestedLineStorageKey.orEmpty()}|$withVideo"

    fun isDuplicate(key: String?, lastKey: String?, lastAtMs: Long, nowMs: Long): Boolean =
        key == lastKey && (nowMs - lastAtMs) < DEDUPE_WINDOW_MS

    fun isPendingExpired(createdAtMs: Long, nowMs: Long): Boolean =
        (nowMs - createdAtMs) > PENDING_EXPIRY_MS
}
