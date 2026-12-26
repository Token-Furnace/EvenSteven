package org.evensteven.phone.report

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashLoopGuardTest {

    @Test
    fun threeCrashesWithinHourSuppresses() {
        val now = System.currentTimeMillis()
        val stamps = listOf(now - 60000, now - 30000, now - 5000)
        assertTrue(CrashCapture.suppressPrompt(stamps, now))
        assertEquals(3, CrashCapture.crashesWithinHour(stamps, now))
    }

    @Test
    fun twoCrashesWithinHourDoesNotSuppress() {
        val now = System.currentTimeMillis()
        val stamps = listOf(now - 60000, now - 30000)
        assertFalse(CrashCapture.suppressPrompt(stamps, now))
        assertEquals(2, CrashCapture.crashesWithinHour(stamps, now))
    }

    @Test
    fun crashesOutsideHourWindowDoNotCount() {
        val now = System.currentTimeMillis()
        val stamps = listOf(now - 3_600_001, now - 7200000)
        assertFalse(CrashCapture.suppressPrompt(stamps, now))
        assertEquals(0, CrashCapture.crashesWithinHour(stamps, now))
    }

    @Test
    fun persistedHistoryCountsAndPrunesOutsideWindow() {
        val dir = File.createTempFile("crashhist", "").apply { delete(); mkdir() }
        try {
            val now = System.currentTimeMillis()
            assertEquals(1, CrashCapture.recordCrashTimestamp(dir, now - 3_600_000 - 10))
            assertEquals(1, CrashCapture.readHistory(dir).size)
            // the stale entry is pruned when a fresh crash is recorded
            assertEquals(1, CrashCapture.recordCrashTimestamp(dir, now))
            val kept = CrashCapture.readHistory(dir)
            assertEquals(1, kept.size)
            assertTrue(Math.abs(kept.first() - now) < 5000)
        } finally {
            dir.deleteRecursively()
        }
    }
}
