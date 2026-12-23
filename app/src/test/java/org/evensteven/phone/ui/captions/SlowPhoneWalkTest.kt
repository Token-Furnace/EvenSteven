package org.evensteven.phone.ui.captions

import org.evensteven.phone.model.SlowPhoneCaptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #834: every path through the slow-phone walkthrough, and that only its last tap chooses. */
class SlowPhoneWalkTest {

    /** Every tap sequence that ends in a choice, without using Back. */
    private fun paths(
        walk: SlowPhoneWalk = SlowPhoneWalk(),
        taps: List<SlowPhonePick> = emptyList(),
    ): Map<List<SlowPhonePick>, SlowPhoneCaptions> = SlowPhonePick.entries.flatMap { pick ->
        val next = walk.pick(pick)
        when {
            next.choice != null -> listOf(taps + pick to next.choice)
            next.walk != walk -> paths(next.walk, taps + pick).toList()
            else -> emptyList()
        }
    }.toMap()

    @Test
    fun theseAreAllThePaths() {
        val both = SlowPhonePick.BOTH
        val one = SlowPhonePick.ONE_SIDE
        val them = SlowPhonePick.OTHER_PERSON_LIVE
        val me = SlowPhonePick.ME_LIVE
        assertEquals(
            mapOf(
                listOf(both, them) to SlowPhoneCaptions.MY_SIDE_LATER,
                listOf(both, me, SlowPhonePick.RECORD_OTHER_PERSON) to SlowPhoneCaptions.THEIR_SIDE_LATER,
                listOf(one, them) to SlowPhoneCaptions.OTHER_PERSON_ONLY,
                listOf(one, me) to SlowPhoneCaptions.MY_SIDE_ONLY,
                listOf(SlowPhonePick.OFF) to SlowPhoneCaptions.OFF,
            ),
            paths(),
        )
    }

    @Test
    fun backGoesOneStepAndForgetsNothingNeeded() {
        assertNull(SlowPhoneWalk().back())
        val which = SlowPhoneWalk().pick(SlowPhonePick.BOTH).walk
        val confirm = which.pick(SlowPhonePick.ME_LIVE).walk
        assertEquals(which, confirm.back())
        assertEquals(SlowPhoneWalk(), which.back())
    }
}
