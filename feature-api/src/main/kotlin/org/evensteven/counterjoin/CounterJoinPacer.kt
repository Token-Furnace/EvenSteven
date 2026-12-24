package org.evensteven.counterjoin

/**
 * Pacing policy for counter-join piece sends (tracking #747, spec line 11 rule 3 / rule 9).
 *
 * The budget counts EVERY piece per sender and per recipient in four windows:
 * minute / 10 min / hour / day, epoch-aligned tumbling buckets. A piece send is
 * refused when any window of either key is at its limit; the refusal stops the
 * sequence (spec rule 9).
 *
 * Windows are evaluated for the sender first, then the recipient, each in the
 * order minute, ten-minute, hour, day; the first exceeded window determines the
 * [Verdict.Refused.code] (`pace.minute`, `pace.ten`, `pace.hour`, `pace.day`).
 * Refused pieces consume nothing. Allowed pieces are counted in all four
 * windows of both keys.
 *
 * Counts live in a bounded access-order LRU (256 keys, same pattern as
 * RemoteControlRateLimiter), so random sender/recipient strings cannot grow
 * memory without limit while active keys stay recent.
 *
 * Pure JVM logic, no platform imports. Clock injected for tests.
 */
class CounterJoinPacer(
    private val clockMs: () -> Long,
    private val senderLimits: PacerLimits = PacerLimits.defaultSender(),
    private val recipientLimits: PacerLimits = PacerLimits.defaultRecipient(),
) {

    sealed class Verdict {
        data object Allowed : Verdict()
        data class Refused(val code: String) : Verdict()
    }

    /**
     * Counts for one key, keyed by (window size, bucket index). At most four
     * entries (one per window size) are kept: stale buckets are pruned on write.
     */
    private data class WindowBucket(val windowMs: Long, val bucketIndex: Long)

    private class KeyState {
        val counts: HashMap<WindowBucket, Int> = HashMap(8)
    }

    // Access-order LinkedHashMap for deterministic LRU eviction. Sender keys use
    // the "S:" prefix and recipient keys the "R:" prefix, so the same string as
    // sender and recipient is counted as two independent keys.
    private val keys: LinkedHashMap<String, KeyState> =
        object : LinkedHashMap<String, KeyState>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KeyState>?): Boolean =
                size > MAX_TRACKED_KEYS
        }

    /**
     * Check every window of [sender] and [recipient] at now; when allowed the
     * piece is counted in all four windows of both keys (consume). Refused
     * consumes nothing.
     */
    @Synchronized
    fun tryConsume(sender: String, recipient: String): Verdict {
        val now = clockMs()
        val senderKey = senderKey(sender)
        val recipientKey = recipientKey(recipient)

        refusedCode(senderKey, senderLimits, now)?.let { return Verdict.Refused(it) }
        refusedCode(recipientKey, recipientLimits, now)?.let { return Verdict.Refused(it) }

        consume(senderKey, now)
        consume(recipientKey, now)
        return Verdict.Allowed
    }

    /**
     * Diagnostics only: current-bucket counts for the injected clock's `now`.
     * Labels are `sender.minute`, `sender.ten`, `sender.hour`, `sender.day`,
     * `recipient.minute`, `recipient.ten`, `recipient.hour`, `recipient.day`.
     */
    @Synchronized
    fun windowCounts(sender: String, recipient: String): Map<String, Int> {
        val now = clockMs()
        val senderState = keys[senderKey(sender)]
        val recipientState = keys[recipientKey(recipient)]
        val result = LinkedHashMap<String, Int>(WINDOW_MS.size * 2)
        for (i in WINDOW_MS.indices) {
            val bucketIndex = bucketIndex(now, WINDOW_MS[i])
            result["sender.${WINDOW_LABELS[i]}"] = senderState?.count(WINDOW_MS[i], bucketIndex) ?: 0
        }
        for (i in WINDOW_MS.indices) {
            val bucketIndex = bucketIndex(now, WINDOW_MS[i])
            result["recipient.${WINDOW_LABELS[i]}"] = recipientState?.count(WINDOW_MS[i], bucketIndex) ?: 0
        }
        return result
    }

    private fun refusedCode(key: String, limits: PacerLimits, now: Long): String? {
        val state = keys[key]
        val limitValues = intArrayOf(limits.perMinute, limits.perTenMinute, limits.perHour, limits.perDay)
        for (i in WINDOW_MS.indices) {
            val count = state?.count(WINDOW_MS[i], bucketIndex(now, WINDOW_MS[i])) ?: 0
            if (count >= limitValues[i]) return REFUSAL_CODES[i]
        }
        return null
    }

    private fun consume(key: String, now: Long) {
        val state = keys.getOrPut(key) { KeyState() }
        for (i in WINDOW_MS.indices) {
            val windowMs = WINDOW_MS[i]
            val index = bucketIndex(now, windowMs)
            // Drop stale buckets for this window size so each key keeps <= 4 entries.
            state.counts.keys.removeAll { it.windowMs == windowMs && it.bucketIndex != index }
            val bucket = WindowBucket(windowMs, index)
            state.counts[bucket] = (state.counts[bucket] ?: 0) + 1
        }
    }

    private fun KeyState.count(windowMs: Long, bucketIndex: Long): Int =
        counts[WindowBucket(windowMs, bucketIndex)] ?: 0

    private fun senderKey(sender: String): String = "S:$sender"

    private fun recipientKey(recipient: String): String = "R:$recipient"

    private fun bucketIndex(nowMs: Long, windowMs: Long): Long = Math.floorDiv(nowMs, windowMs)

    // No public API addition: private companion constants below.
    private companion object {
        const val MAX_TRACKED_KEYS = 256

        val WINDOW_MS = longArrayOf(60_000L, 600_000L, 3_600_000L, 86_400_000L)
        val WINDOW_LABELS = arrayOf("minute", "ten", "hour", "day")
        val REFUSAL_CODES = arrayOf("pace.minute", "pace.ten", "pace.hour", "pace.day")
    }
}

data class PacerLimits(
    val perMinute: Int,
    val perTenMinute: Int,
    val perHour: Int,
    val perDay: Int,
) {
    companion object {
        // Provisional defaults (spec gives no numbers; a measurement slice may
        // change them). Kept as constants so they are easy to adjust in one place.
        // One text has up to 20 pieces and 5 s spacing puts about 12 of them in a
        // minute: a smaller limit would always stop a long text halfway.
        private const val DEFAULT_PER_MINUTE = 20
        private const val DEFAULT_PER_TEN_MINUTE = 40
        private const val DEFAULT_PER_HOUR = 120
        private const val DEFAULT_PER_DAY = 1000

        fun defaultSender(): PacerLimits = PacerLimits(
            DEFAULT_PER_MINUTE,
            DEFAULT_PER_TEN_MINUTE,
            DEFAULT_PER_HOUR,
            DEFAULT_PER_DAY,
        )

        fun defaultRecipient(): PacerLimits = PacerLimits(
            DEFAULT_PER_MINUTE,
            DEFAULT_PER_TEN_MINUTE,
            DEFAULT_PER_HOUR,
            DEFAULT_PER_DAY,
        )
    }
}
