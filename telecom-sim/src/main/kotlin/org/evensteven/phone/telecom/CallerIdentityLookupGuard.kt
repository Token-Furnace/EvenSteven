package org.evensteven.phone.telecom

/**
 * Generation-token guard for async caller-identity lookups.
 *
 * Confinement: all methods are called only on the same thread that owns the
 * surrounding CellularCallManager (still in :app, #17) Telecom callback /
 * main-handler state (the manager's existing callback threading). No synchronization is provided; do
 * not call from concurrent threads.
 *
 * Keys are call identity strings (the manager's stable per-call id). Tokens are
 * monotonic per key so a replaced number, invalidation, or teardown makes any
 * in-flight completion stale.
 */
class CallerIdentityLookupGuard {
    private data class Entry(val numberKey: String, val token: Long)

    private val entries = mutableMapOf<String, Entry>()
    private var nextToken: Long = 1L

    /**
     * Starts (or replaces) the lookup generation for [callKey] and [numberKey].
     * Returns a fresh token that is current only until the next [begin],
     * [invalidate], or [invalidateAll] affecting this key.
     */
    fun begin(callKey: String, numberKey: String): Long {
        val token = nextToken++
        entries[callKey] = Entry(numberKey = numberKey, token = token)
        return token
    }

    /** True only when [token] is the current generation for [callKey]/[numberKey]. */
    fun isCurrent(callKey: String, numberKey: String, token: Long): Boolean {
        val entry = entries[callKey] ?: return false
        return entry.token == token && entry.numberKey == numberKey
    }

    /** Drops any current token for [callKey], making in-flight completions stale. */
    fun invalidate(callKey: String) {
        entries.remove(callKey)
    }

    /** Drops all tokens (service teardown / global reset). */
    fun invalidateAll() {
        entries.clear()
    }
}

/**
 * Pure apply gate for one completed async contacts lookup (issue #29/#30):
 * the result may be applied only while its generation token is still
 * current, contacts permission is still held, the presentation policy still
 * allows a lookup for the call's *current* details, and the call still
 * carries the number the lookup was started for. Any false input discards
 * the completion without touching the cache.
 *
 * Public (not internal): the #17 slice moves this file to :telecom-sim,
 * from where :app's CellularCallManager could not call an internal decl
 * (train #353 compile error at the call site).
 */
fun shouldApplyLookupResult(
    isCurrent: Boolean,
    hasPermission: Boolean,
    allowsLookup: Boolean,
    currentNumber: String,
    queriedNumber: String,
): Boolean = isCurrent && hasPermission && allowsLookup && currentNumber == queriedNumber
