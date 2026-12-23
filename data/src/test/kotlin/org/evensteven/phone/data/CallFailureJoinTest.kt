package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun windowKeepsCallEndAroundExpectedEndStartPlusDuration() {
        // B4 repair: system DATE is the call *start*; expected end is
        // DATE + talk duration. The window anchors there, not at DATE.
        val rowDateMs = 1_700_000_000_000L
        val neverConnected = CallFailureJoin.OutgoingRow(rowDateMs, 0L)
        val rows = listOf(
            fail(1, rowDateMs - CallFailureJoin.WINDOW_BEFORE_MS),
            fail(2, rowDateMs + CallFailureJoin.WINDOW_AFTER_MS),
            fail(3, rowDateMs - CallFailureJoin.WINDOW_BEFORE_MS - 1),
            fail(4, rowDateMs + CallFailureJoin.WINDOW_AFTER_MS + 1),
            fail(5, rowDateMs),
            // B4 consequence 2: a no-answer attempt that rang >60 s before
            // failing still joins (ring allowance after the expected end).
            fail(6, rowDateMs + 90_000L),
        )
        val kept = CallFailureJoin.inWindow(neverConnected, rows).map { it.id }
        assertEquals(listOf(1L, 2L, 5L, 6L), kept.sorted())

        // A connected 30 s row: a failure ending at its start (before the
        // talk time even elapsed) is outside; one ending within the 10 s
        // tolerance before the expected end, or after it, is inside.
        val connected30 = CallFailureJoin.OutgoingRow(rowDateMs, 30L)
        val keptConnected = CallFailureJoin.inWindow(
            connected30,
            listOf(
                fail(7, rowDateMs),
                fail(8, rowDateMs + 25_000L),
                fail(9, rowDateMs + 30_000L),
                fail(10, rowDateMs + 35_000L),
            )
        ).map { it.id }
        assertEquals(listOf(8L, 9L, 10L), keptConnected.sorted())
    }

    @Test
    fun nearestPicksClosestEndAndTiesGoToOlderCapture() {
        val rowDateMs = 1_700_000_000_000L
        val row = CallFailureJoin.OutgoingRow(rowDateMs, 0L)
        // id 9 is nearest (exact), id 7 further out, id 2 same distance as id 1 but newer.
        val rows = listOf(
            fail(1, rowDateMs - 5_000),
            fail(2, rowDateMs + 5_000),
            fail(9, rowDateMs),
            fail(7, rowDateMs + 60_000),
        )
        assertEquals(9L, CallFailureJoin.nearest(row, rows)?.id)
        // Tie around the expected end: id 3 (older capture) wins over id 5.
        val tie = listOf(fail(5, rowDateMs + 5_000), fail(3, rowDateMs - 5_000))
        assertEquals(3L, CallFailureJoin.nearest(row, tie)?.id)
    }

    @Test
    fun nearestOutsideWindowOrEmptyIsNull() {
        val rowDateMs = 1_700_000_000_000L
        val row = CallFailureJoin.OutgoingRow(rowDateMs, 0L)
        assertNull(CallFailureJoin.nearest(row, emptyList()))
        assertNull(
            CallFailureJoin.nearest(
                row,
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
        // One scarce failure inside both rows' window (expected ends: start
        // and start + 30 s): the never-connected row (durationSec == 0) claims
        // it first, though the connected row is nearer; that one gets none.
        val failures = listOf(fail(1, rowDateMs + 30_000L))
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

    @Test
    fun decodeCarriesDirectionAndNeverConnectedFlags() {
        // B2/B4: the stored flags survive the JSON round-trip so the join
        // can filter to real failed outgoing captures; absent keys (legacy
        // rows) decode to the conservative defaults.
        val snapshot = CallFailureJoin.decodeFailureSnapshot(
            """{"v":1,"telecomCode":3,"isIncoming":false,"neverConnected":true}"""
        )
        assertTrue(snapshot != null)
        assertFalse(checkNotNull(snapshot).fields.isIncoming)
        assertTrue(snapshot.fields.neverConnected)

        val legacy = CallFailureJoin.decodeFailureSnapshot("""{"v":1,"telecomCode":3}""")
        assertFalse(checkNotNull(legacy).fields.isIncoming)
        assertFalse(legacy.fields.neverConnected)
    }
}
