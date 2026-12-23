package org.evensteven.phone.sip

/**
 * Bounded bookkeeping for the callback-driven dead-comm-device Bluetooth
 * re-apply (#831 D1/D4 follow-up, P1+P2).
 *
 * The engine claims a posted re-apply when the SDK reports a device change
 * while Bluetooth is the applied route; the posted block re-reads Android's
 * communication device and only then applies. Two proven bookkeeping holes
 * in the previous one-shot set are closed here:
 *
 *  - P1 (rearm hole): the old set entry was added before posting and removed
 *    only when a later callback/apply observed the comm device as Bluetooth
 *    or the route left Bluetooth. A successful posted re-apply that ended
 *    with the comm device still not Bluetooth therefore spent the one shot
 *    forever, and a second, distinct device-change callback in the same
 *    dead-comm episode was silently skipped. Here the in-flight claim is
 *    released when the posted attempt finishes (`finishClaim`), while the
 *    per-episode attempt count is retained, so the next distinct callback
 *    may claim a further attempt instead of being dropped by a stale entry.
 *  - P2 (pre-post race): a callback that reads the comm device as Bluetooth
 *    (the clear has not landed yet) must not consume/rearm-and-return on
 *    that stale read. The engine therefore makes no comm-device decision at
 *    callback time: it claims and posts a recheck, and the comm read — and
 *    any episode reset on a Bluetooth observation — happens only inside the
 *    posted block (`resetEpisode` there), never pre-post.
 *
 * The retained per-episode count keeps the original storm bound, loosened
 * from one attempt to [MAX_ATTEMPTS_PER_EPISODE]: our own applies produce
 * device-changed callbacks, so an unbounded rearm could loop
 * setCommunicationDevice/stream restarts while SCO negotiates. At most that
 * many applied attempts are allowed per mismatch episode; the budget resets
 * only on a comm-device Bluetooth observation, on leaving Bluetooth, or on
 * call end (all routed to `resetEpisode` by the engine). Device-latency
 * tuning of the bound is still owed; it is a const policy, not a setting.
 *
 * Kept free of Android/SDK types so plain JVM tests drive the sequences.
 * Methods are synchronized: claims arrive on SDK callback threads while
 * finishes/resets run on the main handler.
 */
class BluetoothDeadCommReapplyBookkeeping(
    private val maxAttemptsPerEpisode: Int = MAX_ATTEMPTS_PER_EPISODE
) {
    init {
        require(maxAttemptsPerEpisode >= 1) {
            "maxAttemptsPerEpisode must be >= 1, was $maxAttemptsPerEpisode"
        }
    }

    private val attemptsByKey = HashMap<String, Int>()
    private val inFlightKeys = HashSet<String>()

    /**
     * Claim the single in-flight posted attempt for [key]. False when an
     * attempt is already posted/in flight (concurrent callbacks dedupe) or
     * the per-episode budget is spent. Claiming does not count an attempt;
     * [recordAttempt] does, once the posted recheck decides to apply.
     */
    @Synchronized
    fun tryClaim(key: String): Boolean {
        if (key in inFlightKeys) return false
        if ((attemptsByKey[key] ?: 0) >= maxAttemptsPerEpisode) return false
        inFlightKeys.add(key)
        return true
    }

    /** Count one applied attempt for [key] in the current episode. */
    @Synchronized
    fun recordAttempt(key: String) {
        attemptsByKey[key] = (attemptsByKey[key] ?: 0) + 1
    }

    /**
     * Release the in-flight claim when the posted attempt has finished
     * (applied, skipped by a guard, or reset). The episode count is retained
     * on purpose (P1): finishing an attempt must not resurrect the stale
     * one-shot, nor grant a fresh budget — only [resetEpisode] does that.
     */
    @Synchronized
    fun finishClaim(key: String) {
        inFlightKeys.remove(key)
    }

    /**
     * End the mismatch episode for [key]: drop both the in-flight claim and
     * the attempt count. The engine calls this on a comm-device Bluetooth
     * observation (posted recheck or apply start), on leaving Bluetooth
     * (cycle leaves ON_BLUETOOTH), and on call end.
     */
    @Synchronized
    fun resetEpisode(key: String) {
        inFlightKeys.remove(key)
        attemptsByKey.remove(key)
    }

    /** Applied attempts recorded for [key] in the current episode (0 if none). */
    @Synchronized
    fun attemptsFor(key: String): Int = attemptsByKey[key] ?: 0

    /** Whether a posted attempt for [key] is currently claimed/in flight. */
    @Synchronized
    fun isClaimInFlight(key: String): Boolean = key in inFlightKeys

    companion object {
        /**
         * Maximum applied dead-comm re-applies per mismatch episode: the
         * first attempt plus bounded retries on later distinct callbacks.
         */
        const val MAX_ATTEMPTS_PER_EPISODE: Int = 3
    }
}
