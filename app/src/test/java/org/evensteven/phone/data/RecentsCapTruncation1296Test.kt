package org.evensteven.phone.data

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1296 truncated-hint decision at the pure level the fix introduces, plus the
 * source pins that keep the plumbing honest without an Android runtime
 * (precedent: CallLogOrdering609Test reads the live repository source).
 */
class RecentsCapTruncation1296Test {

    @Test
    fun hitRecentsCapIsTrueOnlyAtExactlyCap() {
        assertTrue(hitRecentsCap(2000, 2000))
        assertFalse(hitRecentsCap(1999, 2000))
        assertFalse(hitRecentsCap(0, 2000))
        assertFalse(hitRecentsCap(1, 2000))
        // Past the cap cannot be read by a LIMIT, but the decision stays false.
        assertFalse(hitRecentsCap(2001, 2000))
        assertFalse(hitRecentsCap(Int.MAX_VALUE, 2000))
    }

    @Test
    fun hitRecentsCapIsFalseForAnyOtherCap() {
        assertTrue(hitRecentsCap(5, 5))
        assertFalse(hitRecentsCap(5, 6))
        assertFalse(hitRecentsCap(6, 5))
    }

    @Test
    fun repositoryRaisesBothHistoryCapsToTheNamedConstant() {
        val source = File(
            listOf(
                "src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt",
                "app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"
            ).first { File(it).exists() }
        ).readText()
        assertTrue(source.contains("private const val RECENTS_HISTORY_CAP = 2000"))
        assertTrue(source.contains("LIMIT \$RECENTS_HISTORY_CAP"))
        assertTrue(source.contains("count < RECENTS_HISTORY_CAP"))
        // No magic 2000 outside the named constant in the two cap sites.
        val sipSite = source.substringAfter("FROM sip_call_logs ORDER BY")
            .substringBefore("null")
        assertFalse(sipSite.contains("LIMIT 2000"))
    }

    @Test
    fun repositoryPublishesTheTruncatedFlagWithTheRows() {
        val source = File(
            listOf(
                "src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt",
                "app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"
            ).first { File(it).exists() }
        ).readText()
        assertTrue(source.contains("val callLogsTruncated: StateFlow<Boolean>"))
        assertTrue(source.contains("_callLogsTruncated.value = sipTruncated == true || cellularTruncated"))
        assertTrue(source.contains("val sipTruncated = sipLogs?.let { hitRecentsCap(it.size, RECENTS_HISTORY_CAP) }"))
        assertTrue(source.contains("cellularTruncated = hitRecentsCap(cellularRows.size, RECENTS_HISTORY_CAP)"))
        // A failed local SIP read keeps the previous flag, like the rows.
        assertTrue(source.contains("if (sipLogs != null) {"))
    }

    @Test
    fun recentsTabShowsTheFooterOnlyWhenTruncated() {
        val tab = File(
            listOf(
                "src/main/java/org/evensteven/phone/ui/RecentsTab.kt",
                "app/src/main/java/org/evensteven/phone/ui/RecentsTab.kt"
            ).first { File(it).exists() }
        ).readText()
        assertTrue(tab.contains("truncated: Boolean,"))
        assertTrue(tab.contains("if (truncated) {"))
        assertTrue(tab.contains("RecentsTruncatedFooter(truncatedCap)"))
        assertTrue(tab.contains("R.string.recents_truncated_footer"))
    }

    @Test
    fun mainActivityWiresTheFlagAndCapIntoRecentsTab() {
        val main = File(
            listOf(
                "src/main/java/org/evensteven/phone/ui/MainActivity.kt",
                "app/src/main/java/org/evensteven/phone/ui/MainActivity.kt"
            ).first { File(it).exists() }
        ).readText()
        assertTrue(main.contains("val callLogsTruncated by app.callLogRepository.callLogsTruncated.collectAsState()"))
        assertTrue(main.contains("truncated = callLogsTruncated,"))
        assertTrue(main.contains("truncatedCap = app.callLogRepository.recentsHistoryCap"))
    }
}
