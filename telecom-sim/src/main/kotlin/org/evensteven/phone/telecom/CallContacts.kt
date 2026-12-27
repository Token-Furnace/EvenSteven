package org.evensteven.phone.telecom

/** Accessed on the Telecom callback thread, including lookup completion. */
class CallContacts<C : Any, T : Any> {
    private class Request<T>(
        val number: String,
        val key: Any?,
        var contact: T? = null,
        var completed: Boolean = false
    )
    private val requests = mutableMapOf<C, Request<T>>()

    fun resolve(call: C, number: String, key: Any? = null, start: ((T?) -> Boolean) -> Unit): T? {
        if (number.isBlank()) {
            forget(call)
            return null
        }
        val current = requests[call]
        // Pending reads null until completion; a completed request reads its
        // completed contact, where a completed null is authoritative
        // not-found (e.g. deleted). Same-number reads never relaunch for
        // either state; invalidate/forget/clear or a number change does.
        // Falling back from null to CNAP/number is the display layer's job.
        if (current?.number == number && current.key == key) return current.contact

        val request = Request<T>(number, key)
        requests[call] = request
        start { contact ->
            // A number can change from A to B and back before the first query
            // finishes. Invalidation removes the request, so this identity
            // check also discards completions started before invalidation.
            val active = requests[call] === request
            if (active && !request.completed) {
                request.contact = contact
                request.completed = true
                true
            } else {
                false
            }
        }
        return request.contact
    }

    /** Drops [call]'s request so the next resolve relaunches its lookup. */
    fun invalidate(call: C) {
        requests.remove(call)
    }

    /** Drops every request so the next resolve for each call relaunches. */
    fun invalidateAll() {
        requests.clear()
    }

    fun forget(call: C) {
        requests.remove(call)
    }

    fun clear() = requests.clear()
}
