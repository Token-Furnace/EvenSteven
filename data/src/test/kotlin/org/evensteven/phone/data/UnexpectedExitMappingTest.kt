package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnexpectedExitMappingTest {

    private fun record(reason: Int, ts: Long = 1000L, status: Int = 0) =
        UnexpectedExitMapping.fromReason(reason, ts, status, 100, "1.1.9-dev", 12, 35)

    @Test
    fun fullReasonTableMapsVerifiedConstants() {
        // every verified constant, prompt-worthy ones to their category
        assertEquals(UnexpectedExitCategory.CRASH, record(UnexpectedExitMapping.REASON_CRASH)?.category)
        assertEquals(UnexpectedExitCategory.CRASH_NATIVE, record(UnexpectedExitMapping.REASON_CRASH_NATIVE)?.category)
        assertEquals(UnexpectedExitCategory.ANR, record(UnexpectedExitMapping.REASON_ANR)?.category)
        assertEquals(UnexpectedExitCategory.LOW_MEMORY, record(UnexpectedExitMapping.REASON_LOW_MEMORY)?.category)
        assertEquals(UnexpectedExitCategory.SIGNALLED, record(UnexpectedExitMapping.REASON_SIGNALLED)?.category)
        assertEquals(UnexpectedExitCategory.EXCESSIVE_RESOURCE, record(UnexpectedExitMapping.REASON_EXCESSIVE_RESOURCE_USAGE)?.category)
        assertEquals(UnexpectedExitCategory.INITIALIZATION_FAILURE, record(UnexpectedExitMapping.REASON_INITIALIZATION_FAILURE)?.category)
        assertEquals(UnexpectedExitCategory.FREEZER, record(UnexpectedExitMapping.REASON_FREEZER)?.category)
        // never-prompt reasons -> null
        assertNull(record(UnexpectedExitMapping.REASON_UNKNOWN))
        assertNull(record(UnexpectedExitMapping.REASON_EXIT_SELF))
        assertNull(record(UnexpectedExitMapping.REASON_PERMISSION_CHANGE))
        assertNull(record(UnexpectedExitMapping.REASON_USER_REQUESTED))
        assertNull(record(UnexpectedExitMapping.REASON_USER_STOPPED))
        assertNull(record(UnexpectedExitMapping.REASON_DEPENDENCY_DIED))
        assertNull(record(UnexpectedExitMapping.REASON_OTHER))
        assertNull(record(UnexpectedExitMapping.REASON_PACKAGE_STATE_CHANGE))
        assertNull(record(UnexpectedExitMapping.REASON_PACKAGE_UPDATED))
    }

    @Test
    fun unknownAndNegativeReasonsNeverPrompt() {
        assertNull(record(999))
        assertNull(record(-1))
        assertNull(record(17)) // MEMORY_LIMITER, newer: unknown here
        assertNull(record(18)) // ANOMALY, newer: unknown here
        assertNull(record(Int.MAX_VALUE))
    }

    @Test
    fun recordCarriesAllowlistFieldsWithSignalStatusOnly() {
        val sig = record(UnexpectedExitMapping.REASON_SIGNALLED, ts = 5000L, status = 11)
        assertEquals(11, sig?.status)
        assertEquals(5000L, sig?.timestampMs)
        assertEquals(100, sig?.importance)
        assertEquals("1.1.9-dev", sig?.buildVersion)
        assertEquals(12, sig?.buildCode)
        assertEquals(35, sig?.apiLevel)
        // non-SIGNALLED deaths zero the status even when a raw value arrives
        val crash = record(UnexpectedExitMapping.REASON_CRASH, ts = 6000L, status = 42)
        assertEquals(0, crash?.status)
        // CRASH_NATIVE keeps the signal number in status()
        val native = record(UnexpectedExitMapping.REASON_CRASH_NATIVE, ts = 7000L, status = 11)
        assertEquals(11, native?.status)
        assertEquals(UnexpectedExitCategory.CRASH_NATIVE, native?.category)
    }

    @Test
    fun unseenFiltersPromptWorthyStrictWatermarkAscending() {
        val base = 1000L
        val crash = record(UnexpectedExitMapping.REASON_CRASH, ts = base + 10)!!
        val anr = record(UnexpectedExitMapping.REASON_ANR, ts = base + 30)!!
        val ignored = UnexpectedExitRecord(
            category = UnexpectedExitCategory.IGNORED,
            timestampMs = base + 50,
            status = 0,
            importance = 100,
            buildVersion = "1.1.9-dev",
            buildCode = 12,
            apiLevel = 35,
        )
        val atWatermark = record(UnexpectedExitMapping.REASON_CRASH, ts = base)!!
        val out = UnexpectedExitMapping.unseen(
            listOf(ignored, anr, crash, atWatermark),
            watermarkMs = base,
        )
        assertEquals(listOf(crash, anr), out)
        assertTrue(out.all { it.category != UnexpectedExitCategory.IGNORED })
    }

    @Test
    fun statusZeroedForOtherPromptWorthyReasons() {
        listOf(
            UnexpectedExitMapping.REASON_ANR,
            UnexpectedExitMapping.REASON_LOW_MEMORY,
            UnexpectedExitMapping.REASON_INITIALIZATION_FAILURE,
            UnexpectedExitMapping.REASON_FREEZER,
            UnexpectedExitMapping.REASON_EXCESSIVE_RESOURCE_USAGE,
        ).forEach { reason ->
            assertEquals(0, record(reason, status = 77)?.status)
        }
    }

    @Test
    fun promptWorthyPredicateIsExplicit() {
        val crash = record(UnexpectedExitMapping.REASON_CRASH)!!
        assertTrue(UnexpectedExitMapping.promptWorthy(crash))
        val ignored = UnexpectedExitRecord(
            category = UnexpectedExitCategory.IGNORED,
            timestampMs = 1L,
            status = 0,
            importance = 100,
            buildVersion = "1.1.9-dev",
            buildCode = 12,
            apiLevel = 35,
        )
        assertFalse(UnexpectedExitMapping.promptWorthy(ignored))
        assertTrue(UnexpectedExitMapping.unseen(listOf(ignored, crash), watermarkMs = 0).none { it.category == UnexpectedExitCategory.IGNORED })
    }

    @Test
    fun unseenEmptyWhenNothingNewerThanWatermark() {
        val crash = record(UnexpectedExitMapping.REASON_CRASH, ts = 100)!!
        assertTrue(UnexpectedExitMapping.unseen(listOf(crash), watermarkMs = 100).isEmpty())
        assertTrue(UnexpectedExitMapping.unseen(emptyList(), watermarkMs = 0).isEmpty())
    }

    @Test
    fun isSameDeathWindowEdges() {
        assertTrue(UnexpectedExitMapping.isSameDeath(1000L, 1000L))
        assertTrue(UnexpectedExitMapping.isSameDeath(1000L, 1000L + 60_000L)) // exactly window
        assertTrue(UnexpectedExitMapping.isSameDeath(1000L + 60_000L, 1000L)) // reversed order
        assertTrue(!UnexpectedExitMapping.isSameDeath(1000L, 1000L + 60_001L))
        assertTrue(!UnexpectedExitMapping.isSameDeath(1000L, 1000L - 60_001L))
        assertTrue(!UnexpectedExitMapping.isSameDeath(null, 1000L))
        assertTrue(!UnexpectedExitMapping.isSameDeath(null, 0L))
        // custom window
        assertTrue(UnexpectedExitMapping.isSameDeath(5000L, 5005L, windowMs = 10))
        assertTrue(!UnexpectedExitMapping.isSameDeath(5000L, 5011L, windowMs = 10))
    }

    @Test
    fun systemCleanupOfABackgroundAppIsNotAPrompt() {
        fun killed(reason: Int, importance: Int) =
            UnexpectedExitMapping.fromReason(reason, 1L, 0, importance, "1", 1, 35)!!
        val cached = 400
        val foregroundService = 125
        assertFalse(UnexpectedExitMapping.promptWorthy(killed(UnexpectedExitMapping.REASON_LOW_MEMORY, cached)))
        assertTrue(UnexpectedExitMapping.promptWorthy(killed(UnexpectedExitMapping.REASON_LOW_MEMORY, foregroundService)))
        assertTrue(UnexpectedExitMapping.promptWorthy(killed(UnexpectedExitMapping.REASON_ANR, cached)))
    }
}
