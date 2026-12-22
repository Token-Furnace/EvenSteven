package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #833 honest call-failure reporting join: pure window/nearest behaviour of
 * [CallFailureJoin] with fake rows (Int/Long/String only, JVM).
 */
class CallFailureJoinTest {

    private fun fail(id: Long, endedAtMs: Long) = CallFailureJoin.StoredCallFailure(
        id = id,
        endedAtMs = endedAtMs,
        chainJson = "{\"v\":1,\"telecomCode\":$id}"
    )

    @Test
    fun windowKeepsCallEndAroundSystemRowDate() {
        val rowDateMs = 1_700_000_000_000L
        val rows = listOf(
            fail(1, rowDateMs - CallFailureJoin.WINDOW_BEFORE_MS),
            fail(2, rowDateMs + CallFailureJoin.WINDOW_AFTER_MS),
            fail(3, rowDateMs - CallFailureJoin.WINDOW_BEFORE_MS - 1),
            fail(4, rowDateMs + CallFailureJoin.WINDOW_AFTER_MS + 1),
            fail(5, rowDateMs),
        )
        val kept = CallFailureJoin.inWindow(rowDateMs, rows).map { it.id }
        assertEquals(listOf(1L, 2L, 5L), kept.sorted())
    }

    @Test
    fun nearestPicksClosestEndAndTiesGoToOlderCapture() {
        val rowDateMs = 1_700_000_000_000L
        // id 9 is nearest (exact), id 7 tie further out, id 2 same distance as id 1 but newer.
        val rows = listOf(
            fail(1, rowDateMs - 10_000),
            fail(2, rowDateMs + 10_000),
            fail(9, rowDateMs),
            fail(7, rowDateMs - 60_000),
        )
        assertEquals(9L, CallFailureJoin.nearest(rowDateMs, rows)?.id)
        // Tie: id 1 (older capture) wins over id 2 at equal distance.
        val tie = listOf(fail(5, rowDateMs + 5_000), fail(3, rowDateMs - 5_000))
        assertEquals(3L, CallFailureJoin.nearest(rowDateMs, tie)?.id)
    }

    @Test
    fun nearestOutsideWindowOrEmptyIsNull() {
        val rowDateMs = 1_700_000_000_000L
        assertNull(CallFailureJoin.nearest(rowDateMs, emptyList()))
        assertNull(
            CallFailureJoin.nearest(
                rowDateMs,
                listOf(fail(1, rowDateMs - CallFailureJoin.WINDOW_BEFORE_MS - 1))
            )
        )
    }

    @Test
    fun keepLastRowsBoundIsFifty() {
        assertEquals(50, CallFailureJoin.KEEP_LAST_ROWS)
    }

    @Test
    fun neverConnectedOutgoingRowsClaimFailureRowsFirst() {
        val rowDateMs = 1_700_000_000_000L
        // One scarce failure inside both rows' window: the never-connected
        // row (durationSec == 0) claims it first, the connected row gets none.
        val failures = listOf(fail(1, rowDateMs))
        val rows = listOf(
            CallFailureJoin.OutgoingRow(rowDateMs, 0L),
            CallFailureJoin.OutgoingRow(rowDateMs, 30L),
        )
        assertEquals(mapOf(0 to 1L), CallFailureJoin.claimFailureJoins(rows, failures))
        // The connected row alone still joins when nothing else competes.
        val alone = CallFailureJoin.claimFailureJoins(
            listOf(CallFailureJoin.OutgoingRow(rowDateMs, 30L)),
            failures
        )
        assertEquals(mapOf(0 to 1L), alone)
        // Connected rows offered before a never-connected row do not steal it:
        // ordering is never-connected tier first regardless of list position.
        val reordered = listOf(
            CallFailureJoin.OutgoingRow(rowDateMs, 30L),
            CallFailureJoin.OutgoingRow(rowDateMs, 0L),
        )
        assertEquals(mapOf(1 to 1L), CallFailureJoin.claimFailureJoins(reordered, failures))
    }

    @Test
    fun eachRowTakesSingleNearestFailureRowWithoutReuse() {
        val rowDateMs = 1_700_000_000_000L
        val failures = listOf(
            fail(1, rowDateMs - 5_000),
            fail(2, rowDateMs + 5_000),
        )
        // Two never-connected rows both nearest failure 1: first (list order)
        // claims it, the second falls to failure 2.
        val rows = listOf(
            CallFailureJoin.OutgoingRow(rowDateMs, 0L),
            CallFailureJoin.OutgoingRow(rowDateMs, 0L),
        )
        assertEquals(mapOf(0 to 1L, 1 to 2L), CallFailureJoin.claimFailureJoins(rows, failures))
    }
}
