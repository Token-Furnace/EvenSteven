package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: every row of the slow-phone plan, and what storage may assume. */
class SlowPhoneCaptionsTest {

    private fun plan(speed: CaptionSpeed, choice: SlowPhoneCaptions) = CaptionPlan.of(speed, choice)

    @Test
    fun unknownAndFastCaptionBothSidesLiveWhateverTheChoice() {
        for (speed in listOf(CaptionSpeed.UNKNOWN, CaptionSpeed.FAST)) {
            for (choice in SlowPhoneCaptions.entries) {
                val plan = plan(speed, choice)
                assertEquals("$speed/$choice", SideCaptions.LIVE, plan.far)
                assertEquals("$speed/$choice", SideCaptions.LIVE, plan.near)
                assertFalse("$speed/$choice", plan.ask)
                assertNull("$speed/$choice", plan.savedSide)
            }
        }
    }

    @Test
    fun slowAskKeepsOtherPersonLiveAndOwnSideOffWithoutAskingToStore() {
        val plan = plan(CaptionSpeed.SLOW, SlowPhoneCaptions.ASK)
        assertEquals(SideCaptions.LIVE, plan.far)
        assertEquals(SideCaptions.NONE, plan.near)
        assertTrue(plan.ask)
        assertNull(plan.savedSide)
    }

    @Test
    fun slowMySideLaterSavesTheOwnSide() {
        val plan = plan(CaptionSpeed.SLOW, SlowPhoneCaptions.MY_SIDE_LATER)
        assertEquals(SideCaptions.LIVE, plan.far)
        assertEquals(SideCaptions.SAVE_FOR_LATER, plan.near)
        assertFalse(plan.ask)
        assertEquals(CaptionDirection.NEAR, plan.savedSide)
    }

    @Test
    fun slowTheirSideLaterSavesTheOtherPerson() {
        val plan = plan(CaptionSpeed.SLOW, SlowPhoneCaptions.THEIR_SIDE_LATER)
        assertEquals(SideCaptions.SAVE_FOR_LATER, plan.far)
        assertEquals(SideCaptions.LIVE, plan.near)
        assertFalse(plan.ask)
        assertEquals(CaptionDirection.FAR, plan.savedSide)
    }

    @Test
    fun slowOnlyChoicesCaptionOneSideLiveAndStoreNothing() {
        assertEquals(
            CaptionPlan(SideCaptions.LIVE, SideCaptions.NONE, ask = false),
            plan(CaptionSpeed.SLOW, SlowPhoneCaptions.OTHER_PERSON_ONLY),
        )
        assertEquals(
            CaptionPlan(SideCaptions.NONE, SideCaptions.LIVE, ask = false),
            plan(CaptionSpeed.SLOW, SlowPhoneCaptions.MY_SIDE_ONLY),
        )
        assertEquals(
            CaptionPlan(SideCaptions.NONE, SideCaptions.NONE, ask = false),
            plan(CaptionSpeed.SLOW, SlowPhoneCaptions.OFF),
        )
    }

    @Test
    fun onlyTheTwoLaterChoicesSaveAudioAndOnlyTheirsRecordsTheOtherPerson() {
        assertEquals(
            listOf(SlowPhoneCaptions.MY_SIDE_LATER, SlowPhoneCaptions.THEIR_SIDE_LATER),
            SlowPhoneCaptions.entries.filter { it.savesAudio },
        )
        assertEquals(
            listOf(SlowPhoneCaptions.THEIR_SIDE_LATER),
            SlowPhoneCaptions.entries.filter { it.recordsOtherPerson },
        )
    }

    @Test
    fun unknownStoredValuesStayAsk() {
        for (raw in listOf(null, "", "MY_SIDE", "later", "NEAR")) {
            assertEquals("$raw", SlowPhoneCaptions.ASK, SlowPhoneCaptions.fromStorage(raw))
        }
        for (choice in SlowPhoneCaptions.entries) {
            assertEquals(choice, SlowPhoneCaptions.fromStorage(choice.name))
        }
    }

    @Test
    fun anyLiveIsFalseOnlyWhenNeitherSideIsLive() {
        assertFalse(plan(CaptionSpeed.SLOW, SlowPhoneCaptions.OFF).anyLive)
        for (choice in SlowPhoneCaptions.entries) {
            if (choice != SlowPhoneCaptions.OFF) {
                assertTrue("$choice", plan(CaptionSpeed.SLOW, choice).anyLive)
            }
        }
    }

    @Test
    fun writeUpInfoDefaultsToNearWithoutAFailure() {
        val info = WriteUpInfo(NearWriteUp.PENDING)
        assertEquals(CaptionDirection.NEAR, info.side)
        assertNull(info.failure)
    }
}
