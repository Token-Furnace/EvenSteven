package org.evensteven.phone.telecom

import org.evensteven.phone.screening.ScreeningCallResponse

/**
 * Exactly-once gate for the single [ScreeningCallScreeningService] respond site.
 *
 * Telecom expects one screening response per call. A duplicate `onScreenCall`
 * delivery for the same call must never produce a second `respondToCall`: the
 * first response is final for Telecom, and a late duplicate would at best be
 * ignored and at worst act on a recycled call identity.
 *
 * The gate is keyed by call identity instead of a single boolean so
 * simultaneous calls each get their own response, and it retains only the
 * most recent [maxRetainedCallIds] identities so a long-lived dialer process
 * cannot grow without bound. A duplicate arriving after its identity was
 * evicted (many calls later) could respond again; real duplicate callbacks
 * arrive within the same call, far inside this window.
 *
 * A callback that sends nothing (outgoing direction guard, or
 * [CallScreeningDecision.NO_RESPONSE_DELEGATE_TO_DEFAULT] after role loss)
 * does not consume the identity: if a later delivery for the same call does
 * produce a response, it is still sent exactly once.
 */
class ScreeningRespondOnce(
    private val maxRetainedCallIds: Int = DEFAULT_MAX_RETAINED_CALL_IDS,
) {
    init {
        require(maxRetainedCallIds > 0) { "maxRetainedCallIds must be positive" }
    }

    private val order = ArrayDeque<String>()
    private val retained = HashSet<String>()

    /**
     * Returns [response] when [decision] sends one and [callKey] has not
     * responded yet; returns null when the adapter must send nothing.
     */
    @Synchronized
    fun onScreenCall(
        callKey: String,
        decision: CallScreeningDecision,
        response: ScreeningCallResponse,
    ): ScreeningCallResponse? {
        if (decision == CallScreeningDecision.NO_RESPONSE_DELEGATE_TO_DEFAULT) return null
        // Defensive: a non-responding flag never consumes the identity.
        if (!response.respond) return null
        if (!claimLocked(callKey)) return null
        return response
    }

    /** Retained identities, for the memory-bound pinning test. */
    @Synchronized
    fun retainedCount(): Int = retained.size

    private fun claimLocked(callKey: String): Boolean {
        if (!retained.add(callKey)) return false
        order.addLast(callKey)
        while (order.size > maxRetainedCallIds) retained.remove(order.removeFirst())
        return true
    }

    companion object {
        const val DEFAULT_MAX_RETAINED_CALL_IDS: Int = 64
    }
}
