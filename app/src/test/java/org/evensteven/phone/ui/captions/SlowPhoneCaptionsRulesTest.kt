package org.evensteven.phone.ui.captions

import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.SlowPhoneCaptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: leaving a choice that saves audio deletes what waits, confirmed when some waits. */
class SlowPhoneCaptionsRulesTest {

    private val saving = setOf(SlowPhoneCaptions.MY_SIDE_LATER, SlowPhoneCaptions.THEIR_SIDE_LATER)

    @Test
    fun onlyLeavingASavingChoiceDeletes() {
        for (from in SlowPhoneCaptions.entries) for (to in SlowPhoneCaptions.entries) {
            assertEquals("$from -> $to", from in saving && to != from, SlowPhoneCaptionsRules.deletesAudio(from, to))
        }
    }

    @Test
    fun confirmsOnlyWhenAudioWaits() {
        for (from in saving) {
            assertTrue(SlowPhoneCaptionsRules.needsConfirmation(from, SlowPhoneCaptions.OFF, 1))
            assertFalse(SlowPhoneCaptionsRules.needsConfirmation(from, SlowPhoneCaptions.OFF, 0))
        }
        assertFalse(
            SlowPhoneCaptionsRules.needsConfirmation(SlowPhoneCaptions.ASK, SlowPhoneCaptions.MY_SIDE_LATER, 3)
        )
    }

    @Test
    fun asksWhenCaptionsAreOnAndThePhoneIsKnownSlow() {
        assertTrue(SlowPhoneCaptionsRules.asksNow(true, CaptionSpeed.SLOW))
        assertFalse(SlowPhoneCaptionsRules.asksNow(false, CaptionSpeed.SLOW))
        assertFalse(SlowPhoneCaptionsRules.asksNow(true, CaptionSpeed.FAST))
        assertFalse(SlowPhoneCaptionsRules.asksNow(true, CaptionSpeed.UNKNOWN))
    }
}
