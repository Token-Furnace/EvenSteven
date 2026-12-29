package org.evensteven.phone.service

/** A successful native request can precede its end callback, or the callback can run inline. */
internal class SipEndRequests(private val scheduleCheck: (() -> Unit) -> Unit) {
    /**
     * [reasonText] is the user-visible end reason (#754 "connection lost"):
     * it is returned with the cause to the end callback so Telecom gets the
     * same honest description as the in-call UI.
     */
    data class Ended(val cause: Int, val reasonText: String? = null, val platformEnd: Boolean = false)

    private class Pending(val cause: Int, val reasonText: String?, val platformEnd: Boolean)

    private val pending = mutableMapOf<String, Pending>()

    @Synchronized
    fun request(
        id: String,
        cause: Int,
        ownsCall: () -> Boolean,
        hasCall: () -> Boolean,
        send: () -> Boolean,
        finish: () -> Unit,
        reconcile: () -> Boolean,
        reasonText: String? = null,
        /** #833 R2: true when the end is platform/Telecom-caused, not our own hangup. */
        platformEnd: Boolean = false,
    ): Boolean {
        if (id.isBlank() || !ownsCall() || id in pending || !hasCall()) return false
        val request = Pending(cause, reasonText, platformEnd)
        pending[id] = request
        var waiting = false
        var sent = false
        try {
            sent = send()
            if (!sent || pending[id] !== request || !ownsCall()) return sent
            // A successful baresip decline can remove the call without an end callback.
            waiting = hasCall()
            if (!waiting) {
                finish()
            } else {
                scheduleCheck {
                    if (pending[id] === request && ownsCall() && reconcile()) {
                        // Only another user action may issue a new request.
                        pending.remove(id, request)
                    }
                }
            }
            return sent
        } finally {
            if (!waiting) pending.remove(id, request)
        }
    }

    /**
     * Atomically claim an end before running the offline-defer branch. The claim
     * remains until [ended] so a second End cannot record a second owed BYE.
     */
    @Synchronized
    fun defer(
        id: String,
        cause: Int,
        ownsCall: () -> Boolean,
        hasCall: () -> Boolean,
        defer: () -> Boolean,
        reasonText: String? = null,
        platformEnd: Boolean = false,
    ): Boolean {
        if (id.isBlank() || !ownsCall() || id in pending || !hasCall()) return false
        val request = Pending(cause, reasonText, platformEnd)
        pending[id] = request
        var deferred = false
        try {
            deferred = defer()
            return deferred
        } finally {
            if (!deferred) pending.remove(id, request)
        }
    }

    @Synchronized
    fun ended(id: String): Ended? = pending.remove(id)?.let { Ended(it.cause, it.reasonText, it.platformEnd) }

    /** #1488: read the pending end without consuming it (the end callback still owns it). */
    fun peek(id: String): Ended? = pending[id]?.let { Ended(it.cause, it.reasonText, it.platformEnd) }

    /** #833 R2: true while an end request is in flight (used to tell an app hangup from a platform disconnect). */
    @Synchronized
    fun hasPending(id: String): Boolean = pending[id] != null
}
