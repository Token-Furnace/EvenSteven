package org.evensteven.phone.service

import java.util.UUID

internal data class SipDialRequest(
    val number: String,
    val accountId: String,
    val displayName: String,
    val withVideo: Boolean,
    // #59 fix-4: when true, this outgoing leg is staged as the second SIP leg (same account).
    val asSecondaryLeg: Boolean = false
)

/** Telecom can report creation or failure after the caller has already fallen back. */
internal class PendingSipOutgoing(private val elapsedMs: () -> Long) {
    private data class Entry(val id: String, val request: SipDialRequest, val started: Long)
    private var pending: Entry? = null

    @Synchronized
    fun isBusy(): Boolean {
        val entry = pending ?: return false
        if (elapsedMs() - entry.started in 0L..10_000L) return true
        pending = null
        return false
    }

    @Synchronized
    fun register(request: SipDialRequest): String? {
        if (isBusy()) return null
        val id = UUID.randomUUID().toString()
        pending = Entry(id, request, elapsedMs())
        return id
    }

    @Synchronized
    fun take(id: String): SipDialRequest? {
        val entry = pending ?: return null
        if (entry.id != id || !isBusy()) return null
        pending = null
        return entry.request
    }

    /**
     * Removes any pending entry regardless of id/expiry.
     *
     * Used by coordinator engine disposal (issue #46 fix D): clearing
     * before shutdown prevents a late Telecom/outgoing callback from
     * taking the request and resurrecting engine work mid-disposal.
     * No-op when nothing is pending.
     */
    @Synchronized
    fun clear() {
        pending = null
    }
}
