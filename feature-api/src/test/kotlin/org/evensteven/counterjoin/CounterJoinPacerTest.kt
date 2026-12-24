package org.evensteven.counterjoin

import org.evensteven.counterjoin.CounterJoinPacer.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests for CounterJoinPacer (#747 pacing slice): four tumbling windows per
 * sender key and per recipient key, epoch-aligned to the injected wall clock.
 */
class CounterJoinPacerTest {

    private class FakeClock(var now: Long = 0L) {
        fun advance(ms: Long) { now += ms }
        fun set(ms: Long) { now = ms }
        fun supplier(): () -> Long = { now }
    }

    private val minuteMs = 60_000L
    private val tenMinuteMs = 600_000L
    private val hourMs = 3_600_000L
    private val dayMs = 86_400_000L

    private val allLabels = listOf(
        "sender.minute", "sender.ten", "sender.hour", "sender.day",
        "recipient.minute", "recipient.ten", "recipient.hour", "recipient.day",
    )

    private fun limits(
        minute: Int = 100_000,
        ten: Int = 100_000,
        hour: Int = 100_000,
        day: Int = 100_000,
    ): PacerLimits = PacerLimits(minute, ten, hour, day)

    private fun pacer(
        clock: FakeClock,
        sender: PacerLimits = limits(),
        recipient: PacerLimits = limits(),
    ): CounterJoinPacer = CounterJoinPacer(
        clockMs = clock.supplier(),
        senderLimits = sender,
        recipientLimits = recipient,
    )

    private fun assertAllowed(verdict: Verdict) {
        assertEquals(Verdict.Allowed, verdict)
    }

    private fun assertRefused(code: String, verdict: Verdict) {
        assertEquals(Verdict.Refused(code), verdict)
    }

    @Test
    fun pieceIsCountedInAllFourWindowsOfBothKeys() {
        val clock = FakeClock(1_000L)
        val pacer = pacer(clock)
        repeat(3) { assertAllowed(pacer.tryConsume("+15550001", "+15550002")) }

        val counts = pacer.windowCounts("+15550001", "+15550002")
        assertEquals(8, counts.size)
        allLabels.forEach { label -> assertEquals(label, 3, counts[label]) }
    }

    @Test
    fun multiplePiecesMidSequenceAreCountedInSameWindow() {
        val clock = FakeClock(123_456L)
        val pacer = pacer(clock, sender = limits(minute = 10), recipient = limits(minute = 10))
        for (i in 1..10) {
            assertAllowed(pacer.tryConsume("s", "r"))
            val counts = pacer.windowCounts("s", "r")
            allLabels.forEach { label -> assertEquals("after piece $i ($label)", i, counts[label]) }
        }
        // 11th piece in the same minute is refused and counts stay at 10.
        assertRefused("pace.minute", pacer.tryConsume("s", "r"))
        val afterRefusal = pacer.windowCounts("s", "r")
        allLabels.forEach { label -> assertEquals(label, 10, afterRefusal[label]) }
    }

    @Test
    fun pieceAtExactBucketEdgeBelongsToNewBucket() {
        val clock = FakeClock(0L)
        val pacer = pacer(clock)
        assertAllowed(pacer.tryConsume("s", "r"))
        assertEquals(1, pacer.windowCounts("s", "r")["sender.minute"])
        assertEquals(1, pacer.windowCounts("s", "r")["recipient.minute"])

        // Just before the edge: still the old bucket.
        clock.set(minuteMs - 1)
        assertEquals(1, pacer.windowCounts("s", "r")["sender.minute"])
        assertEquals(1, pacer.windowCounts("s", "r")["recipient.minute"])

        // Exactly on the edge: new bucket, old count gone, ten-window still holds it.
        clock.set(minuteMs)
        val atEdge = pacer.windowCounts("s", "r")
        assertEquals(0, atEdge["sender.minute"])
        assertEquals(0, atEdge["recipient.minute"])
        assertEquals(1, atEdge["sender.ten"])
        assertEquals(1, atEdge["recipient.ten"])

        // A piece right on the edge is counted in the new minute bucket.
        assertAllowed(pacer.tryConsume("s", "r"))
        val after = pacer.windowCounts("s", "r")
        assertEquals(1, after["sender.minute"])
        assertEquals(1, after["recipient.minute"])
        assertEquals(2, after["sender.ten"])
        assertEquals(2, after["recipient.ten"])
    }

    @Test
    fun rolloverFreesMinuteBudgetAtExactMinuteBoundary() {
        val edge = 7 * minuteMs // epoch-aligned minute edge: 420_000
        val clock = FakeClock(edge - 1)
        val pacer = pacer(clock, sender = limits(minute = 2), recipient = limits(minute = 2))

        assertAllowed(pacer.tryConsume("s", "r"))
        assertAllowed(pacer.tryConsume("s", "r"))
        assertRefused("pace.minute", pacer.tryConsume("s", "r"))
        // Just before the edge: still refused, budget not freed early.
        clock.set(edge - 1)
        assertRefused("pace.minute", pacer.tryConsume("s", "r"))
        assertEquals(2, pacer.windowCounts("s", "r")["sender.minute"])

        // At the exact boundary: minute window is empty and the next piece passes.
        clock.set(edge)
        val atEdge = pacer.windowCounts("s", "r")
        assertEquals(0, atEdge["sender.minute"])
        assertEquals(0, atEdge["recipient.minute"])
        assertEquals(2, atEdge["sender.ten"])
        assertEquals(2, atEdge["recipient.ten"])
        assertAllowed(pacer.tryConsume("s", "r"))
        val after = pacer.windowCounts("s", "r")
        assertEquals(1, after["sender.minute"])
        assertEquals(1, after["recipient.minute"])
        assertEquals(3, after["sender.ten"])
        assertEquals(3, after["recipient.ten"])
    }

    @Test
    fun rolloverFreesTenMinuteBudgetAtExactEpochAlignedBoundary() {
        val edge = 7 * tenMinuteMs // 4_200_000
        val clock = FakeClock(edge - 1)
        val pacer = pacer(
            clock,
            sender = limits(minute = 1000, ten = 1, hour = 1000, day = 1000),
            recipient = limits(minute = 1000, ten = 1000, hour = 1000, day = 1000),
        )
        assertAllowed(pacer.tryConsume("s", "r"))
        assertRefused("pace.ten", pacer.tryConsume("s", "r"))
        clock.set(edge - 1)
        assertRefused("pace.ten", pacer.tryConsume("s", "r"))
        assertEquals(1, pacer.windowCounts("s", "r")["sender.ten"])

        clock.set(edge)
        assertEquals(0, pacer.windowCounts("s", "r")["sender.ten"])
        assertAllowed(pacer.tryConsume("s", "r"))
        assertEquals(1, pacer.windowCounts("s", "r")["sender.ten"])
    }

    @Test
    fun rolloverFreesHourBudgetAtExactEpochAlignedBoundary() {
        val edge = 7 * hourMs // 25_200_000
        val clock = FakeClock(edge - 1)
        val pacer = pacer(
            clock,
            sender = limits(minute = 1000, ten = 1000, hour = 1, day = 1000),
            recipient = limits(minute = 1000, ten = 1000, hour = 1000, day = 1000),
        )
        assertAllowed(pacer.tryConsume("s", "r"))
        assertRefused("pace.hour", pacer.tryConsume("s", "r"))
        clock.set(edge - 1)
        assertRefused("pace.hour", pacer.tryConsume("s", "r"))
        assertEquals(1, pacer.windowCounts("s", "r")["sender.hour"])

        clock.set(edge)
        assertEquals(0, pacer.windowCounts("s", "r")["sender.hour"])
        assertAllowed(pacer.tryConsume("s", "r"))
        assertEquals(1, pacer.windowCounts("s", "r")["sender.hour"])
    }

    @Test
    fun rolloverFreesDayBudgetAtExactEpochAlignedBoundary() {
        val edge = 7 * dayMs // 604_800_000
        val clock = FakeClock(edge - 1)
        val pacer = pacer(
            clock,
            sender = limits(minute = 1000, ten = 1000, hour = 1000, day = 1),
            recipient = limits(minute = 1000, ten = 1000, hour = 1000, day = 1000),
        )
        assertAllowed(pacer.tryConsume("s", "r"))
        assertRefused("pace.day", pacer.tryConsume("s", "r"))
        clock.set(edge - 1)
        assertRefused("pace.day", pacer.tryConsume("s", "r"))
        assertEquals(1, pacer.windowCounts("s", "r")["sender.day"])

        clock.set(edge)
        assertEquals(0, pacer.windowCounts("s", "r")["sender.day"])
        assertAllowed(pacer.tryConsume("s", "r"))
        assertEquals(1, pacer.windowCounts("s", "r")["sender.day"])
    }

    @Test
    fun negativeClockUsesFloorAlignedBuckets() {
        val clock = FakeClock(-1L)
        val pacer = pacer(clock)
        // -1ms lies in minute bucket -1, not bucket 0.
        assertAllowed(pacer.tryConsume("s", "r"))
        assertEquals(1, pacer.windowCounts("s", "r")["sender.minute"])
        clock.set(0L) // exact edge into bucket 0
        assertEquals(0, pacer.windowCounts("s", "r")["sender.minute"])
    }

    @Test
    fun senderAndRecipientAreCountedIndependently() {
        // Sender at limit, each recipient still has room.
        val clock1 = FakeClock(0L)
        val p1 = pacer(clock1, sender = limits(minute = 2), recipient = limits(minute = 10))
        assertAllowed(p1.tryConsume("s", "r1"))
        assertAllowed(p1.tryConsume("s", "r2"))
        assertRefused("pace.minute", p1.tryConsume("s", "r3"))
        assertEquals(2, p1.windowCounts("s", "r3")["sender.minute"])
        assertEquals(0, p1.windowCounts("s", "r3")["recipient.minute"])
        assertEquals(1, p1.windowCounts("s", "r1")["recipient.minute"])

        // Recipient at limit, each sender still has room.
        val clock2 = FakeClock(0L)
        val p2 = pacer(clock2, sender = limits(minute = 10), recipient = limits(minute = 2))
        assertAllowed(p2.tryConsume("s1", "r"))
        assertAllowed(p2.tryConsume("s2", "r"))
        assertRefused("pace.minute", p2.tryConsume("s3", "r"))
        assertEquals(2, p2.windowCounts("s3", "r")["recipient.minute"])
        assertEquals(0, p2.windowCounts("s3", "r")["sender.minute"])
        assertEquals(1, p2.windowCounts("s1", "r")["sender.minute"])
    }

    @Test
    fun sameStringAsSenderAndRecipientIsTwoIndependentKeys() {
        val clock = FakeClock(0L)
        val pacer = pacer(clock, sender = limits(minute = 2), recipient = limits(minute = 10))
        assertAllowed(pacer.tryConsume("x", "x"))
        assertAllowed(pacer.tryConsume("x", "x"))
        assertRefused("pace.minute", pacer.tryConsume("x", "x"))
        val counts = pacer.windowCounts("x", "x")
        assertEquals(2, counts["sender.minute"])
        assertEquals(2, counts["recipient.minute"])
    }

    @Test
    fun refusedPieceConsumesNothing() {
        // Sender-side refusal leaves both keys untouched.
        val clock1 = FakeClock(0L)
        val p1 = pacer(clock1, sender = limits(minute = 1), recipient = limits())
        assertAllowed(p1.tryConsume("s", "r"))
        assertRefused("pace.minute", p1.tryConsume("s", "r"))
        val counts1 = p1.windowCounts("s", "r")
        assertEquals(1, counts1["sender.minute"])
        assertEquals(1, counts1["sender.ten"])
        assertEquals(1, counts1["sender.hour"])
        assertEquals(1, counts1["sender.day"])
        assertEquals(1, counts1["recipient.minute"])
        assertEquals(1, counts1["recipient.ten"])
        assertEquals(1, counts1["recipient.hour"])
        assertEquals(1, counts1["recipient.day"])

        // Recipient-side refusal must not consume an uninvolved sender either.
        val clock2 = FakeClock(0L)
        val p2 = pacer(clock2, sender = limits(), recipient = limits(minute = 1))
        assertAllowed(p2.tryConsume("s1", "r"))
        assertRefused("pace.minute", p2.tryConsume("s2", "r"))
        val counts2 = p2.windowCounts("s2", "r")
        assertEquals(0, counts2["sender.minute"])
        assertEquals(0, counts2["sender.ten"])
        assertEquals(0, counts2["sender.hour"])
        assertEquals(0, counts2["sender.day"])
        assertEquals(1, counts2["recipient.minute"])
        assertEquals(1, counts2["recipient.day"])
    }

    @Test
    fun minuteExceededWinsEvenWhenLongerWindowsHaveRoom() {
        val clock = FakeClock(0L)
        val pacer = pacer(
            clock,
            sender = limits(minute = 1, ten = 40, hour = 120, day = 1000),
            recipient = limits(minute = 1, ten = 40, hour = 120, day = 1000),
        )
        assertAllowed(pacer.tryConsume("s", "r"))
        assertRefused("pace.minute", pacer.tryConsume("s", "r"))
        val counts = pacer.windowCounts("s", "r")
        assertEquals(1, counts["sender.minute"])
        assertEquals(1, counts["sender.hour"])
        assertEquals(1, counts["sender.day"])
    }

    @Test
    fun firstExceededWindowInOrderMinuteTenHourDayWins() {
        val clock = FakeClock(0L)
        val minuteWins = pacer(clock, sender = limits(minute = 1, ten = 1, hour = 1, day = 1))
        assertAllowed(minuteWins.tryConsume("s", "r"))
        assertRefused("pace.minute", minuteWins.tryConsume("s", "r"))

        val tenWins = pacer(clock, sender = limits(minute = 2, ten = 1, hour = 2, day = 2))
        assertAllowed(tenWins.tryConsume("s", "r"))
        assertRefused("pace.ten", tenWins.tryConsume("s", "r"))

        val hourWins = pacer(clock, sender = limits(minute = 2, ten = 2, hour = 1, day = 2))
        assertAllowed(hourWins.tryConsume("s", "r"))
        assertRefused("pace.hour", hourWins.tryConsume("s", "r"))

        val dayWins = pacer(clock, sender = limits(minute = 2, ten = 2, hour = 2, day = 1))
        assertAllowed(dayWins.tryConsume("s", "r"))
        assertRefused("pace.day", dayWins.tryConsume("s", "r"))
    }

    @Test
    fun senderWindowsAreCheckedBeforeRecipientWindows() {
        val clock = FakeClock(0L)
        // Sender ten at limit; recipient minute at limit. Sender ten wins over
        // recipient minute because all sender windows precede recipient windows.
        val p1 = pacer(
            clock,
            sender = limits(minute = 100, ten = 1, hour = 100, day = 100),
            recipient = limits(minute = 1, ten = 100, hour = 100, day = 100),
        )
        assertAllowed(p1.tryConsume("s", "r"))
        assertRefused("pace.ten", p1.tryConsume("s", "r"))

        // Sender day at limit; recipient minute at limit. Sender day still wins.
        val p2 = pacer(
            clock,
            sender = limits(minute = 100, ten = 100, hour = 100, day = 1),
            recipient = limits(minute = 1, ten = 100, hour = 100, day = 100),
        )
        assertAllowed(p2.tryConsume("s", "r"))
        assertRefused("pace.day", p2.tryConsume("s", "r"))

        // Sender minute at limit; recipient ten at limit. Sender minute wins.
        val p3 = pacer(
            clock,
            sender = limits(minute = 1, ten = 100, hour = 100, day = 100),
            recipient = limits(minute = 100, ten = 1, hour = 100, day = 100),
        )
        assertAllowed(p3.tryConsume("s", "r"))
        assertRefused("pace.minute", p3.tryConsume("s", "r"))
    }

    @Test
    fun limitsAreInjectableAndAppliedPerRole() {
        val clock = FakeClock(0L)
        val pacer = pacer(
            clock,
            sender = limits(minute = 2, ten = 3, hour = 4, day = 5),
            recipient = limits(minute = 6, ten = 7, hour = 8, day = 9),
        )
        assertAllowed(pacer.tryConsume("s", "r"))
        assertAllowed(pacer.tryConsume("s", "r"))
        assertRefused("pace.minute", pacer.tryConsume("s", "r"))
        val counts = pacer.windowCounts("s", "r")
        assertEquals(2, counts["sender.minute"])
        assertEquals(2, counts["sender.ten"])
        assertEquals(2, counts["sender.hour"])
        assertEquals(2, counts["sender.day"])
        assertEquals(2, counts["recipient.minute"])
        assertEquals(2, counts["recipient.day"])
    }

    @Test
    fun defaultCompanionLimitsArePresentAndUsedByDefault() {
        val expected = PacerLimits(20, 40, 120, 1000)
        assertEquals(expected, PacerLimits.defaultSender())
        assertEquals(expected, PacerLimits.defaultRecipient())

        val clock = FakeClock(0L)
        val pacer = CounterJoinPacer(clockMs = clock.supplier())
        for (i in 1..20) assertAllowed(pacer.tryConsume("s", "r"))
        assertRefused("pace.minute", pacer.tryConsume("s", "r"))
        val counts = pacer.windowCounts("s", "r")
        assertEquals(20, counts["sender.minute"])
        assertEquals(20, counts["sender.day"])
        assertEquals(20, counts["recipient.minute"])
        assertEquals(20, counts["recipient.day"])
    }

    @Test
    fun windowCountsReportsAllLabelsZeroForUnknownKeys() {
        val clock = FakeClock(42_000L)
        val pacer = pacer(clock)
        val counts = pacer.windowCounts("never-seen-sender", "never-seen-recipient")
        assertEquals(allLabels.toSet(), counts.keys)
        allLabels.forEach { label -> assertEquals(label, 0, counts[label]) }
    }

    @Test
    fun evictionKeepsActiveKeysAndDropsColdKeys() {
        val clock = FakeClock(0L)
        val pacer = pacer(clock)
        val activeSender = "active-sender"
        for (i in 0 until 300) {
            assertAllowed(pacer.tryConsume(activeSender, "recipient-$i"))
        }

        // Active sender stays tracked across 300 inserts: all 300 pieces counted.
        val evictedRecipient = pacer.windowCounts(activeSender, "recipient-0")
        for (label in listOf("sender.minute", "sender.ten", "sender.hour", "sender.day")) {
            assertEquals(label, 300, evictedRecipient[label])
        }
        // The cold recipient was evicted, so its counts are gone (bounded memory).
        for (label in listOf("recipient.minute", "recipient.ten", "recipient.hour", "recipient.day")) {
            assertEquals(label, 0, evictedRecipient[label])
        }
        // Most recent recipient is retained with its one piece.
        val recentRecipient = pacer.windowCounts(activeSender, "recipient-299")
        assertEquals(1, recentRecipient["recipient.minute"])
        assertEquals(1, recentRecipient["recipient.day"])

        // Capacity 256: active sender + the 255 most recent recipients survive.
        assertEquals(1, pacer.windowCounts(activeSender, "recipient-45")["recipient.minute"])
        assertEquals(0, pacer.windowCounts(activeSender, "recipient-44")["recipient.minute"])
    }
}
