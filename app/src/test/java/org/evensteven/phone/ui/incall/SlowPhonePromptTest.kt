package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.SlowPhoneCaptions
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: when the slow-phone question may be on screen. */
class SlowPhonePromptTest {

    private fun visible(
        plan: CaptionPlan? = CaptionPlan.of(CaptionSpeed.SLOW, SlowPhoneCaptions.ASK),
        phase: CallPhase = CallPhase.ACTIVE,
        other: Boolean = false,
        keypad: Boolean = false,
        locked: Boolean = false,
        dismissed: String? = null,
    ) = SlowPhonePrompt.visible(plan, "a", phase, other, keypad, locked, dismissed)

    @Test
    fun asksInAPlainActiveCall() = assertTrue(visible())

    @Test
    fun neverOnTheLockScreen() = assertFalse(visible(locked = true))

    @Test
    fun neverOverAnotherCallTheKeypadOrAnUnansweredCall() {
        assertFalse(visible(other = true))
        assertFalse(visible(keypad = true))
        CallPhase.entries.filter { it != CallPhase.ACTIVE }.forEach { assertFalse(it.name, visible(phase = it)) }
    }

    @Test
    fun dismissedIsForThisCallOnly() {
        assertFalse(visible(dismissed = "a"))
        assertTrue(visible(dismissed = "earlier call"))
    }

    @Test
    fun notAskedWhenChosenKeepingUpOrOff() {
        assertFalse(visible(plan = null))
        assertFalse(visible(plan = CaptionPlan.of(CaptionSpeed.UNKNOWN, SlowPhoneCaptions.ASK)))
        assertFalse(visible(plan = CaptionPlan.of(CaptionSpeed.SLOW, SlowPhoneCaptions.OTHER_PERSON_ONLY)))
    }
}
