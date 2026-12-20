package org.evensteven.counterjoin

/**
 * Counter-join send pacing configuration (tracking #747).
 *
 * S (spacing between final answer of piece k and send of piece k+1) is
 * MEASURED per spec line 23 test (1) row 10; until measured use 5 s
 * (spec line 11). Provisional constant flagged; plumb from measurement
 * results later without rebuild if cheap.
 */
object CounterJoinPaceConfig {
    /** Spacing S in ms between final answer of piece k and send of piece k+1. Provisional: 5 s. */
    var spacingMs: Long = 5_000

    /** A dispatched piece with no final answer within this window is unanswered -> stop. Provisional. */
    var unansweredTimeoutMs: Long = 60_000
}
