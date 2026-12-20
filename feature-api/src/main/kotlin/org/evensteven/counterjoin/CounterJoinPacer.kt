package org.evensteven.counterjoin

/**
 * Pacing policy for counter-join piece sends (tracking #747, spec line 11 rule 3 / rule 9).
 *
 * The budget counts EVERY piece per sender and per recipient in four windows:
 * minute / 10 min / hour / day, epoch-aligned tumbling buckets. A piece send is
 * refused when any window of either key is at its limit; the refusal stops the
 * sequence (spec rule 9).
 *
 * Pure JVM logic, no platform imports. Clock injected for tests.
 */
class CounterJoinPacer(
    private val clockMs: () -> Long,
    senderLimits: PacerLimits = PacerLimits.defaultSender(),
    recipientLimits: PacerLimits = PacerLimits.defaultRecipient(),
) {

    sealed class Verdict {
        data object Allowed : Verdict()
        data class Refused(val code: String) : Verdict()
    }

    /**
     * Check every window of [sender] and [recipient] at now; when allowed the
     * piece is counted in all four windows of both keys (consume). Refused
     * consumes nothing.
     */
    fun tryConsume(sender: String, recipient: String): Verdict =
        throw IllegalStateException("pace-logic")

    /** Diagnostics only. */
    fun windowCounts(sender: String, recipient: String): Map<String, Int> =
        throw IllegalStateException("pace-logic")
}

data class PacerLimits(
    val perMinute: Int,
    val perTenMinute: Int,
    val perHour: Int,
    val perDay: Int,
) {
    companion object {
        fun defaultSender(): PacerLimits = PacerLimits(10, 40, 120, 1000)
        fun defaultRecipient(): PacerLimits = PacerLimits(10, 40, 120, 1000)
    }
}
