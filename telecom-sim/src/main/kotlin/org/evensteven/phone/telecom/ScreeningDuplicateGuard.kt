package org.evensteven.phone.telecom

/**
 * Cross-delivery duplicate guard for the screening respond site.
 *
 * `screenAndRespondOnce` guarantees at most one respond within a single
 * `onScreenCall` invocation. Telecom can however deliver the same call to
 * `onScreenCall` more than once; a second response for the same call must
 * never be sent (the first response is final, and a late duplicate could
 * act on a recycled call identity). This guard retains the most recent
 * [maxRetainedCallIds] responded call keys and claims each key exactly
 * once. A callback that sends nothing (no-response delegation) never
 * reaches the respond lambda, so it never consumes the key: a later
 * delivery for the same call can still respond exactly once. A duplicate
 * arriving after its key was evicted (many calls later) could respond
 * again; real duplicates arrive within the same call, far inside this
 * window.
 */
class ScreeningDuplicateGuard(
    private val maxRetainedCallIds: Int = DEFAULT_MAX_RETAINED_CALL_IDS,
) {
    init {
        require(maxRetainedCallIds > 0) { "maxRetainedCallIds must be positive" }
    }

    private val order = ArrayDeque<String>()
    private val retained = HashSet<String>()

    /** True if [callKey] has not responded yet (and records it as responded). */
    @Synchronized
    fun tryClaim(callKey: String): Boolean {
        if (!retained.add(callKey)) return false
        order.addLast(callKey)
        while (order.size > maxRetainedCallIds) retained.remove(order.removeFirst())
        return true
    }

    /** Retained identities, for the memory-bound pinning test. */
    @Synchronized
    fun retainedCount(): Int = retained.size

    companion object {
        const val DEFAULT_MAX_RETAINED_CALL_IDS: Int = 64
    }
}

/**
 * Stable identity of one Telecom call for the exactly-once respond gate
 * (#17 slice 10, moved from :app's ScreeningCallKey.kt): the public
 * `Call.Details` surface exposes no stable call id, so identity is the
 * handle plus the call's creation time: simultaneous calls from the same
 * number differ in creation time, and a duplicate delivery of the same
 * call repeats both fields. A missing handle is named "unknown" rather
 * than left empty so the key is never blank. The Android
 * `Call.Details` overload stays in :app.
 */
fun screeningCallKey(handle: String?, creationTimeMillis: Long): String =
    "${handle ?: "unknown"}@$creationTimeMillis"
