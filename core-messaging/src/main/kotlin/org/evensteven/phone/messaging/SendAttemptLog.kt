package org.evensteven.phone.messaging

/**
 * Durable record that a send attempt has started for [clientRef], written and
 * flushed before the request leaves. Survives process death.
 *
 * The mark also records whether the attempt was made on a route that may
 * safely repeat the same [ProviderOutgoing.clientRef] after no answer
 * ([ProviderMessagePort.retriesNoAnswer], the relay): repeating such an
 * attempt on that same kind of route is safe because the relay dedupes by
 * the reference. An attempt on any other route may already have reached the
 * recipient, so a later route must never send it again by itself (#948).
 */
interface SendAttemptLog {
    /** True when an attempt for [clientRef] is already marked (not yet finished). */
    fun started(clientRef: String): Boolean

    /**
     * True when the marked attempt was made on a route that repeats safely
     * after no answer. False when there is no mark, and for marks whose kind
     * is unknown: those fail closed and block any repeat.
     */
    fun startedOnRetrySafeRoute(clientRef: String): Boolean = false

    /** Durable before it returns. */
    fun markStarted(clientRef: String)

    /**
     * Durable before it returns, recording whether [retriesNoAnswer] of the
     * sending port. The default delegates to [markStarted], whose marks are
     * treated as not retry-safe.
     */
    fun markStarted(clientRef: String, retriesNoAnswer: Boolean) = markStarted(clientRef)

    /** May forget the mark (or keep it); the mark must never grow without bound. */
    fun finished(clientRef: String)
}
