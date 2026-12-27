package org.evensteven.phone.sip

/**
 * Keeps one [CallQualityTracker] per call id. A call's figures survive switching to
 * another call, and are dropped once the call's history row is written (or the call
 * ends without a row). Pure bookkeeping, no Android.
 */
class CallQualityStore {
    private val trackers = LinkedHashMap<String, CallQualityTracker>()

    /** The tracker for [callId], created if missing. */
    fun trackerFor(callId: String): CallQualityTracker = trackers.getOrPut(callId) { CallQualityTracker() }

    /** Current summary for [callId], or null if unknown/no samples. */
    fun summary(callId: String): CallQualitySummary? = trackers[callId]?.summary()

    /** Drop [callId] and return its final summary (if any). */
    fun remove(callId: String): CallQualitySummary? = trackers.remove(callId)?.summary()

    /** True when [callId] is still kept. */
    fun has(callId: String): Boolean = callId in trackers

    /** Number of kept trackers (for leak checks). */
    fun size(): Int = trackers.size
}
