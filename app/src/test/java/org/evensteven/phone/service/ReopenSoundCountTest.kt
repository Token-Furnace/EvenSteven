package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249mic3c executable reproduction of the sound-count watch's pure counting
 * core (ReopenSoundCount, the production logic the loop delegates to). The
 * acceptance counterexample: a rise before an interruption must not let an
 * inherited delta promote PROVEN with zero fresh increases after it.
 */
class ReopenSoundCountTest {

    private fun run(vararg steps: Pair<Boolean, Pair<Long, Long>?>): Pair<Boolean, Int> {
        var st = ReopenSampleState()
        var promoted = false
        var rises = 0
        for ((interrupted, snap) in steps) {
            val out = ReopenSoundCount.observe(st, interrupted, snap?.first, snap?.second)
            st = out.state
            if (out.promoted) promoted = true
            if (out.countedRise) rises++
        }
        return promoted to rises
    }

    @Test
    fun acceptanceCounterexampleCannotPromoteAcrossInterruption() {
        val (promoted, rises) = run(
            false to (100L to 1000L), // first usable baseline
            false to (101L to 1100L), // one rise: advancing 1, no promote
            true to null,             // muted interruption (packets continue unseen)
            false to (120L to 3000L), // first unmuted reading: fresh baseline, no count
            false to (120L to 3000L)  // flat: run broken
        )
        assertFalse("one rise then mute then single unmuted reading must not promote", promoted)
        assertEquals("exactly the pre-interruption rise counted, zero fresh", 1, rises)
    }

    @Test
    fun twoConsecutiveRisingSamplesAfterInterruptionPromote() {
        val (promoted, rises) = run(
            false to (100L to 1000L),
            true to null,
            false to (120L to 3000L),
            false to (121L to 3100L),
            false to (122L to 3200L)
        )
        assertTrue("two consecutive rising samples after fresh baseline promote", promoted)
        assertEquals(2, rises)
    }

    @Test
    fun nullStatsInterruptionResetsFreshBaseline() {
        val (promoted, rises) = run(
            false to (100L to 1000L),
            false to (101L to 1100L),
            false to null,             // null stats interruption
            false to (120L to 3000L),  // fresh baseline, no count
            false to (121L to 3100L),
            false to (122L to 3200L)
        )
        assertTrue("null stats reset then two consecutive rises promote", promoted)
        assertTrue("fresh rises counted after reset", rises >= 3)
    }

    @Test
    fun flatRunBreaksAndDecreaseRebaselinesWithoutCounting() {
        val (promoted, rises) = run(
            false to (100L to 1000L),
            false to (101L to 1100L),
            false to (101L to 1100L), // flat: broken
            false to (90L to 900L),   // decrease: re-baseline, no count
            false to (91L to 910L),
            false to (92L to 920L)
        )
        assertTrue("two consecutive rises after decrease re-baseline promote", promoted)
        assertTrue("rises counted across reset", rises >= 3)
    }
}
