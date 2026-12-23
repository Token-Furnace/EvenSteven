package org.evensteven.phone.ui.settings

import org.evensteven.phone.model.SlowPhoneCaptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: leaving "my side after the call" deletes waiting audio, confirmed when some waits. */
class SlowPhoneCaptionsRulesTest {

    @Test
    fun onlyLeavingMySideLaterDeletes() {
        for (from in SlowPhoneCaptions.entries) for (to in SlowPhoneCaptions.entries) {
            assertEquals(
                "$from -> $to",
                from == SlowPhoneCaptions.MY_SIDE_LATER && to != SlowPhoneCaptions.MY_SIDE_LATER,
                SlowPhoneCaptionsRules.deletesAudio(from, to),
            )
        }
    }

    @Test
    fun confirmsOnlyWhenAudioWaits() {
        val later = SlowPhoneCaptions.MY_SIDE_LATER
        assertTrue(SlowPhoneCaptionsRules.needsConfirmation(later, SlowPhoneCaptions.OFF, 1))
        assertFalse(SlowPhoneCaptionsRules.needsConfirmation(later, SlowPhoneCaptions.OFF, 0))
        assertFalse(SlowPhoneCaptionsRules.needsConfirmation(SlowPhoneCaptions.ASK, later, 3))
    }
}
