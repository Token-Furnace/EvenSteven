package org.evensteven.phone.service

/** A successful native request can precede its end callback, or the callback can run inline. */
internal class SipEndRequests(private val scheduleCheck: (() -> Unit) -> Unit) {
    private class Pending(val cause: Int)

    private val pending = mutableMapOf<String, Pending>()

    fun request(
        id: String,
        cause: Int,
        ownsCall: () -> Boolean,
        hasCall: () -> Boolean,
        send: () -> Boolean,
        finish: () -> Unit,
        reconcile: () -> Boolean,
    ) {
        if (id.isBlank() || !ownsCall() || id in pending || !hasCall()) return
        val request = Pending(cause)
        pending[id] = request
        var waiting = false
        try {
            if (!send() || pending[id] !== request || !ownsCall()) return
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
        } finally {
            if (!waiting) pending.remove(id, request)
        }
    }

    fun ended(id: String): Int? = pending.remove(id)?.cause
}
