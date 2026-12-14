package org.evensteven.phone.telecom

/** Telecom delivers service lifecycle and call callbacks on the main thread. */
internal class InCallBinding<S : Any>(private val clearCalls: () -> Unit) {
    @Volatile
    var current: S? = null
        private set

    fun attach(service: S) {
        if (current === service) return
        current?.let { detach(it) }
        current = service
    }

    fun detach(service: S) {
        if (current !== service) return
        current = null
        clearCalls()
    }

    fun owns(service: S) = current === service
}
