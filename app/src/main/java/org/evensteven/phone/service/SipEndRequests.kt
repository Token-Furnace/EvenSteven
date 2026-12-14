package org.evensteven.phone.service

/** A successful native request can precede its end callback, or the callback can run inline. */
internal class SipEndRequests {
    private val pending = mutableMapOf<String, Int>()

    fun request(
        id: String,
        cause: Int,
        ownsCall: () -> Boolean,
        hasCall: () -> Boolean,
        send: () -> Boolean,
        finish: () -> Unit,
    ) {
        if (id.isBlank() || !ownsCall() || id in pending || !hasCall()) return
        pending[id] = cause
        var waiting = false
        try {
            if (!send() || id !in pending || !ownsCall()) return
            // A successful baresip decline can remove the call without an end callback.
            waiting = hasCall()
            if (!waiting) finish()
        } finally {
            if (!waiting) pending.remove(id)
        }
    }

    fun ended(id: String): Int? = pending.remove(id)
}
