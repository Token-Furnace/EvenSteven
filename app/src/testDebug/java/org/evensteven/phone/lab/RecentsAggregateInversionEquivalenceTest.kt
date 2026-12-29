package org.evensteven.phone.lab

import org.evensteven.phone.data.MergedSeqKey
import org.evensteven.phone.data.MergedSeqOrdering
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class RecentsAggregateInversionEquivalenceTest {

    private val nowMs = 1_700_000_000_000L
    private val day = 86_400_000L

    private fun brute(seqOrder: List<RecentsAggregate.Row>, cutoff: Long): List<Int> {
        var inversions = 0
        var oldAboveRecent = 0
        var oldOld = 0
        var recentRecent = 0
        for (i in seqOrder.indices) {
            val upper = seqOrder[i]
            val upperOld = upper.wall < cutoff
            for (j in i + 1 until seqOrder.size) {
                val lower = seqOrder[j]
                if (upper.wall < lower.wall) {
                    inversions++
                    val lowerOld = lower.wall < cutoff
                    when {
                        upperOld && !lowerOld -> oldAboveRecent++
                        upperOld && lowerOld -> oldOld++
                        !upperOld && !lowerOld -> recentRecent++
                    }
                }
            }
        }
        return listOf(inversions, oldAboveRecent, oldOld, recentRecent)
    }

    @Test
    fun `fenwick inversion counts equal brute reference on randomized shapes`() {
        val rnd = Random(20261227)
        repeat(20) { trial ->
            val n = 60 + rnd.nextInt(340)
            val rows = List(n) { i ->
                val wall = nowMs - rnd.nextLong(0, 30 * day) - (if (rnd.nextBoolean()) rnd.nextLong(0, day) else 0L)
                RecentsAggregate.Row(
                    key = MergedSeqKey("sip", i.toString()),
                    wall = wall,
                    source = "sip",
                )
            }
            val cutoff = nowMs - MergedSeqOrdering.OLD_ARRIVAL_WINDOW_MS
            val brute = brute(rows, cutoff)
            // Re-run compute's BIT section through the public compute with
            // empty seqs/publication so only inversion fields are exercised.
            val counts = RecentsAggregate.compute(rows, emptyMap(), nowMs, emptyList())
            assertEquals("trial $trial inversions", brute[0], counts.inversions)
            assertEquals("trial $trial oldAboveRecent", brute[1], counts.oldAboveRecent)
            assertEquals("trial $trial oldOld", brute[2], counts.oldOld)
            assertEquals("trial $trial recentRecent", brute[3], counts.recentRecent)
        }
    }
}