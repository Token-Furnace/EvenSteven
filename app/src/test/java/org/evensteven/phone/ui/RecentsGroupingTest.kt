package org.evensteven.phone.ui

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * Pure grouping tests for #1383 slice 1: consecutive recents with the same
 * identity/transport/line/day/missed-bucket collapse into one group.
 */
class RecentsGroupingTest {

    private val zoneUtc: ZoneId = ZoneId.of("UTC")

    private fun record(
        key: String,
        number: String = "+15550100",
        name: String = number,
        nameSource: CallerNameSource = CallerNameSource.NUMBER,
        direction: CallDirection = CallDirection.INCOMING,
        outcome: CallOutcome = CallOutcome.ANSWERED,
        transport: CallTransportType = CallTransportType.CELLULAR,
        lineId: CallLineId? = null,
        lineLabel: String = "SIM 1",
        timestampMs: Long = 1_700_000_000_000L
    ) = UnifiedCallRecord(
        uniqueKey = key,
        transportType = transport,
        lineId = lineId,
        lineLabel = lineLabel,
        remoteNumber = number,
        remoteName = name,
        nameSource = nameSource,
        direction = direction,
        outcome = outcome,
        timestampMs = timestampMs,
        durationSec = 30L
    )

    @Test
    fun threeConsecutiveSameNumberBecomeOneGroupCount3HeadNewest() {
        val newest = record("c3", timestampMs = 1_700_000_300_000L)
        val middle = record("c2", timestampMs = 1_700_000_200_000L)
        val oldest = record("c1", timestampMs = 1_700_000_100_000L)
        val groups = groupConsecutiveRecents(listOf(newest, middle, oldest), enabled = true, zoneId = zoneUtc)

        assertEquals(1, groups.size)
        val g = groups.single()
        assertEquals(3, g.count)
        assertEquals("c3", g.head.uniqueKey)
        assertEquals("c3", g.uniqueKey)
        assertEquals(listOf("c3", "c2", "c1"), g.allKeys)
        assertEquals(listOf(newest, middle, oldest), g.calls)
    }

    @Test
    fun nonConsecutiveSameNumberNotGrouped() {
        val a1 = record("a1", number = "+15550100", timestampMs = 1_700_000_300_000L)
        val b = record("b1", number = "+15550200", timestampMs = 1_700_000_200_000L)
        val a2 = record("a2", number = "+15550100", timestampMs = 1_700_000_100_000L)
        val groups = groupConsecutiveRecents(listOf(a1, b, a2), enabled = true, zoneId = zoneUtc)

        assertEquals(3, groups.size)
        assertEquals(listOf("a1", "b1", "a2"), groups.map { it.head.uniqueKey })
        assertTrue(groups.all { it.count == 1 })
    }

    @Test
    fun differentLineIdNotGrouped() {
        val a = record("a", lineId = CallLineId.Sip("acct-1"), timestampMs = 1_700_000_200_000L)
        val b = record("b", lineId = CallLineId.Sip("acct-2"), timestampMs = 1_700_000_100_000L)
        val groups = groupConsecutiveRecents(listOf(a, b), enabled = true, zoneId = zoneUtc)

        assertEquals(2, groups.size)
        assertEquals(listOf("a", "b"), groups.map { it.head.uniqueKey })
    }

    @Test
    fun differentLocalDayNotGroupedAroundMidnightUtc() {
        // Explicit timestamps around UTC midnight: different local calendar days in UTC.
        val justBeforeMidnightUtc = 1_704_153_000_000L // 2024-01-01T23:50:00Z
        val justAfterMidnightUtc = 1_704_154_200_000L  // 2024-01-02T00:10:00Z
        val rBefore = record("before", timestampMs = justBeforeMidnightUtc)
        val rAfter = record("after", timestampMs = justAfterMidnightUtc)
        val groups = groupConsecutiveRecents(listOf(rAfter, rBefore), enabled = true, zoneId = zoneUtc)

        assertEquals(2, groups.size)
        assertEquals(listOf("after", "before"), groups.map { it.head.uniqueKey })
    }

    @Test
    fun missedVsAnsweredNotGrouped() {
        val answered = record("a", direction = CallDirection.INCOMING, outcome = CallOutcome.ANSWERED, timestampMs = 1_700_000_200_000L)
        val missed = record("m", direction = CallDirection.MISSED, outcome = CallOutcome.MISSED, timestampMs = 1_700_000_100_000L)
        val groups = groupConsecutiveRecents(listOf(answered, missed), enabled = true, zoneId = zoneUtc)

        assertEquals(2, groups.size)
        assertEquals(listOf("a", "m"), groups.map { it.head.uniqueKey })
    }

    @Test
    fun missedAndMissedGrouped() {
        val m1 = record("m1", direction = CallDirection.MISSED, outcome = CallOutcome.MISSED, timestampMs = 1_700_000_200_000L)
        val m2 = record("m2", direction = CallDirection.MISSED, outcome = CallOutcome.MISSED, timestampMs = 1_700_000_100_000L)
        val groups = groupConsecutiveRecents(listOf(m1, m2), enabled = true, zoneId = zoneUtc)

        assertEquals(1, groups.size)
        assertEquals(2, groups.single().count)
        assertEquals("m1", groups.single().head.uniqueKey)
    }

    @Test
    fun differentNumberNotGrouped() {
        val a = record("a", number = "+15550100", timestampMs = 1_700_000_200_000L)
        val b = record("b", number = "+15550200", timestampMs = 1_700_000_100_000L)
        val groups = groupConsecutiveRecents(listOf(a, b), enabled = true, zoneId = zoneUtc)

        assertEquals(2, groups.size)
    }

    @Test
    fun disabledReturnsAllSingletonsPreservingOrder() {
        val a = record("a", timestampMs = 1_700_000_300_000L)
        val b = record("b", timestampMs = 1_700_000_200_000L)
        val c = record("c", timestampMs = 1_700_000_100_000L)
        val groups = groupConsecutiveRecents(listOf(a, b, c), enabled = false, zoneId = zoneUtc)

        assertEquals(3, groups.size)
        assertEquals(listOf("a", "b", "c"), groups.map { it.head.uniqueKey })
        assertTrue(groups.all { it.count == 1 })
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c")), groups.map { it.allKeys })
    }

    @Test
    fun sameContactNameDifferentNumbersGrouped() {
        val a = record(
            "a", number = "+15550100", name = "Alice", nameSource = CallerNameSource.CONTACT,
            timestampMs = 1_700_000_200_000L
        )
        val b = record(
            "b", number = "+15550200", name = "Alice", nameSource = CallerNameSource.CONTACT,
            timestampMs = 1_700_000_100_000L
        )
        val groups = groupConsecutiveRecents(listOf(a, b), enabled = true, zoneId = zoneUtc)

        assertEquals(1, groups.size)
        assertEquals(2, groups.single().count)
        assertEquals("a", groups.single().head.uniqueKey)
    }

    @Test
    fun blankAndSentinelNumbersNeverGroupedByNumber() {
        val blank1 = record("b1", number = "", name = "", nameSource = CallerNameSource.UNKNOWN, timestampMs = 1_700_000_200_000L)
        val blank2 = record("b2", number = "", name = "", nameSource = CallerNameSource.UNKNOWN, timestampMs = 1_700_000_100_000L)
        val groupsBlank = groupConsecutiveRecents(listOf(blank1, blank2), enabled = true, zoneId = zoneUtc)
        assertEquals(2, groupsBlank.size)

        val s1 = record("s1", number = "-1", name = "-1", nameSource = CallerNameSource.UNKNOWN, timestampMs = 1_700_000_200_000L)
        val s2 = record("s2", number = "-1", name = "-1", nameSource = CallerNameSource.UNKNOWN, timestampMs = 1_700_000_100_000L)
        val groupsSentinel = groupConsecutiveRecents(listOf(s1, s2), enabled = true, zoneId = zoneUtc)
        assertEquals(2, groupsSentinel.size)

        val s3 = record("s3", number = "-2", name = "-2", nameSource = CallerNameSource.UNKNOWN, timestampMs = 1_700_000_200_000L)
        val s4 = record("s4", number = "-2", name = "-2", nameSource = CallerNameSource.UNKNOWN, timestampMs = 1_700_000_100_000L)
        val groupsSentinel2 = groupConsecutiveRecents(listOf(s3, s4), enabled = true, zoneId = zoneUtc)
        assertEquals(2, groupsSentinel2.size)
    }

    @Test
    fun emptyInputReturnsEmpty() {
        assertTrue(groupConsecutiveRecents(emptyList(), enabled = true, zoneId = zoneUtc).isEmpty())
        assertTrue(groupConsecutiveRecents(emptyList(), enabled = false, zoneId = zoneUtc).isEmpty())
    }

    @Test
    fun recentCallIsMissedByDirectionOrOutcome() {
        val byDirection = record("d", direction = CallDirection.MISSED, outcome = CallOutcome.UNKNOWN)
        val byOutcome = record("o", direction = CallDirection.INCOMING, outcome = CallOutcome.MISSED)
        val answered = record("a", direction = CallDirection.INCOMING, outcome = CallOutcome.ANSWERED)

        assertTrue(recentCallIsMissed(byDirection))
        assertTrue(recentCallIsMissed(byOutcome))
        assertFalse(recentCallIsMissed(answered))
    }

    @Test
    fun nullLineIdSameLabelSameNumberSameDayGroups() {
        val newest = record("a", timestampMs = 1_700_000_200_000L)
        val oldest = record("b", timestampMs = 1_700_000_100_000L)
        val groups = groupConsecutiveRecents(listOf(newest, oldest), enabled = true, zoneId = zoneUtc)

        assertEquals(1, groups.size)
        assertEquals(2, groups.single().count)
        assertEquals("a", groups.single().head.uniqueKey)
        assertEquals(listOf("a", "b"), groups.single().allKeys)
    }

    @Test
    fun nullLineIdDifferentLabelSameNumberSameDayNotGrouped() {
        val simOne = record("a", number = "+15550100", lineLabel = "SIM 1", timestampMs = 1_700_000_200_000L)
        val simTwo = record("b", number = "+15550100", lineLabel = "SIM 2", timestampMs = 1_700_000_100_000L)
        val groups = groupConsecutiveRecents(listOf(simOne, simTwo), enabled = true, zoneId = zoneUtc)

        assertEquals(2, groups.size)
        assertEquals(listOf("a", "b"), groups.map { it.head.uniqueKey })
        assertTrue(groups.all { it.count == 1 })
    }

    @Test
    fun contactNamesDifferingOnlyBySpacesGroupViaTrimmedMatch() {
        val a = record(
            "a", number = "+15550100111", name = "Alice", nameSource = CallerNameSource.CONTACT,
            timestampMs = 1_700_000_200_000L
        )
        val b = record(
            "b", number = "+15550100222", name = " Alice ", nameSource = CallerNameSource.CONTACT,
            timestampMs = 1_700_000_100_000L
        )
        val groups = groupConsecutiveRecents(listOf(a, b), enabled = true, zoneId = zoneUtc)

        assertEquals(1, groups.size)
        assertEquals(2, groups.single().count)
        assertEquals("a", groups.single().head.uniqueKey)
    }
}
