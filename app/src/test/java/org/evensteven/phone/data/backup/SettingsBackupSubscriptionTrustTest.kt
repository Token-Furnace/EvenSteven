package org.evensteven.phone.data.backup

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ES-SMS23 restore-split B conservative: the subscription identity a restore may trust is the line
 * identity, never the subscription integer alone (same integer reused by a different SIM, two
 * subscriptions swapped). Pinned scenarios.
 */
class SettingsBackupSubscriptionTrustTest {

    @Test
    fun sameIntegerSameLineIsTrusted() {
        val (trusted, moves) = SettingsBackupManager.trustedSubscriptionMap(
            fileSimLines = mapOf(1 to "line-P"),
            hereLines = listOf("line-P" to 1),
        )
        assertEquals(setOf(1), trusted)
        assertEquals(emptyMap<Int, Int>(), moves)
    }

    @Test
    fun sameIntegerReusedByDifferentSimIsNotTrusted() {
        val (trusted, moves) = SettingsBackupManager.trustedSubscriptionMap(
            fileSimLines = mapOf(5 to "line-old-x"),
            hereLines = listOf("line-here-y" to 5),
        )
        assertEquals(emptySet<Int>(), trusted)
        assertEquals(emptyMap<Int, Int>(), moves)
    }

    @Test
    fun twoSubsSwappedFollowTheirLines() {
        val (trusted, moves) = SettingsBackupManager.trustedSubscriptionMap(
            fileSimLines = mapOf(1 to "line-P", 2 to "line-Q"),
            hereLines = listOf("line-P" to 2, "line-Q" to 1),
        )
        assertEquals(emptySet<Int>(), trusted)
        assertEquals(mapOf(1 to 2, 2 to 1), moves)
    }

    @Test
    fun ambiguousLineIsNeverTrusted() {
        val (trusted, moves) = SettingsBackupManager.trustedSubscriptionMap(
            fileSimLines = mapOf(1 to "line-P"),
            hereLines = listOf("line-P" to 1, "line-P" to 2),
        )
        assertEquals(emptySet<Int>(), trusted)
        assertEquals(emptyMap<Int, Int>(), moves)
    }

    @Test
    fun unknownFileLineIsNeverTrusted() {
        val (trusted, moves) = SettingsBackupManager.trustedSubscriptionMap(
            fileSimLines = mapOf(1 to "line-gone"),
            hereLines = listOf("line-P" to 1),
        )
        assertEquals(emptySet<Int>(), trusted)
        assertEquals(emptyMap<Int, Int>(), moves)
    }

    @Test
    fun invalidSubscriptionsHereAreNeverTrusted() {
        val (trusted, moves) = SettingsBackupManager.trustedSubscriptionMap(
            fileSimLines = mapOf(1 to "line-P"),
            hereLines = listOf("line-P" to null, "line-Q" to -1, "line-R" to Int.MAX_VALUE),
        )
        assertEquals(emptySet<Int>(), trusted)
        assertEquals(emptyMap<Int, Int>(), moves)
    }
}