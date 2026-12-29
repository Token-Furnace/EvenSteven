package org.evensteven.phone.service

/** Coalesces app and network refresh requests until the engine gate opens. */
internal class OwedSipRefreshController {
    internal data class Pending(val appRefresh: Boolean, val networkReturn: Boolean)

    private var appRefreshOwed = false
    private var networkReturnOwed = false
    val hasPending: Boolean get() = appRefreshOwed || networkReturnOwed

    fun defer(networkReturn: Boolean) {
        if (networkReturn) networkReturnOwed = true else appRefreshOwed = true
    }

    fun clear() {
        appRefreshOwed = false
        networkReturnOwed = false
    }

    /** Leaves requests pending while gated; a successful release consumes once. */
    fun release(gateOpen: Boolean, effect: (Pending) -> Unit): Boolean {
        if (!hasPending || !gateOpen) return false
        val pending = Pending(appRefreshOwed, networkReturnOwed)
        clear()
        effect(pending)
        return true
    }
}
