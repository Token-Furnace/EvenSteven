package org.evensteven.phone.telecom

/** Accessed on the Telecom callback thread, including lookup completion. */
internal class CallContacts<C : Any, T : Any> {
    private class Request<T>(val number: String, var contact: T? = null)
    private val requests = mutableMapOf<C, Request<T>>()

    fun resolve(call: C, number: String, start: ((T) -> Boolean) -> Unit): T? {
        if (number.isBlank()) {
            forget(call)
            return null
        }
        val current = requests[call]
        if (current?.number == number) return current.contact

        val request = Request<T>(number)
        requests[call] = request
        start { contact ->
            // A number can change from A to B and back before the first query finishes.
            val active = requests[call] === request
            if (active) request.contact = contact
            active
        }
        return request.contact
    }

    fun forget(call: C) {
        requests.remove(call)
    }

    fun clear() = requests.clear()
}
