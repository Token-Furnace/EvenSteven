package org.evensteven.phone.messaging

/**
 * Durable record that a send attempt has started for [clientRef], written and
 * flushed before the request leaves. Survives process death.
 */
interface SendAttemptLog {
    /** True when an attempt for [clientRef] is already marked (not yet finished). */
    fun started(clientRef: String): Boolean

    /** Durable before it returns. */
    fun markStarted(clientRef: String)

    /** May forget the mark (or keep it); the mark must never grow without bound. */
    fun finished(clientRef: String)
}
