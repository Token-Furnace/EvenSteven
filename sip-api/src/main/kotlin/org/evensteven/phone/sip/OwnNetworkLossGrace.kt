package org.evensteven.phone.sip

/**
 * Issue #1241 owner decision: when the app knows the phone lost its OWN
 * network, wait about [waitMs] from the loss before ending the call.
 *
 * Pure timer policy, host-testable: time is monotonic milliseconds supplied
 * by the caller, exactly like [MediaHealthMonitor]. The rules it enforces:
 *
 * - one timer per loss event: the first loss of an event arms it, and
 *   duplicate losses while it is armed neither restart nor extend it;
 * - recovery cancels the stale timer: network back cancels the pending end
 *   and only a NEW loss re-arms;
 * - while armed and inside the window the app holds loss-driven ends; when
 *   the window expires with the loss still known the end is owed.
 *
 * It never decides explicit endings: remote hangup, user hangup and
 * remote-only silence (#754, own network fine) are outside this policy.
 */
class OwnNetworkLossGrace(
    private val waitMs: Long = DEFAULT_WAIT_MS,
) {
    private var armed = false
    private var lossAtMs: Long = 0L

    /** True while a grace timer is armed from a known local loss. */
    fun isArmed(): Boolean = armed

    /** Monotonic instant of the loss that armed the timer; undefined when idle. */
    fun lossInstantMs(): Long = lossAtMs

    /**
     * Known local loss at [nowMs]. While a timer is already armed this is a
     * duplicate loss: it neither restarts nor extends the timer (single timer
     * per loss event).
     */
    fun onLocalLoss(nowMs: Long) {
        if (armed) return
        armed = true
        lossAtMs = nowMs
    }

    /** Network is back at [nowMs]: cancels the pending end (stale timer). */
    fun onNetworkBack(nowMs: Long) {
        armed = false
        lossAtMs = 0L
    }

    /** Reset without cancelling semantics (call gone): idle again. */
    fun reset() {
        armed = false
        lossAtMs = 0L
    }

    /**
     * True while the grace holds loss-driven ends: armed and still inside the
     * window from the loss. At or after the expiry the end is owed instead.
     */
    fun holdsEnd(nowMs: Long): Boolean =
        armed && nowMs - lossAtMs < waitMs

    /** True once the grace window has expired while still armed. */
    fun expired(nowMs: Long): Boolean = armed && nowMs - lossAtMs >= waitMs

    companion object {
        /** Owner decision: about 30 seconds from known local loss. */
        const val DEFAULT_WAIT_MS: Long = 30_000L
    }
}
