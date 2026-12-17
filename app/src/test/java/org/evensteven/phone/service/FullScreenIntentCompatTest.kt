package org.evensteven.phone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure API-34 full-screen-intent gate used by both incoming-call
 * notification paths. 34 is UPSIDE_DOWN_CAKE, from which the platform can deny FSI.
 */
class FullScreenIntentCompatTest {

    @Test
    fun shouldSetFullScreenIntent_belowApi34_rawFalse_true() {
        assertTrue(shouldSetFullScreenIntent(sdkInt = 33, canUseFullScreenIntentRaw = false))
    }

    @Test
    fun shouldSetFullScreenIntent_belowApi34_rawTrue_true() {
        assertTrue(shouldSetFullScreenIntent(sdkInt = 33, canUseFullScreenIntentRaw = true))
    }

    @Test
    fun shouldSetFullScreenIntent_atApi34_rawFalse_false() {
        assertFalse(shouldSetFullScreenIntent(sdkInt = 34, canUseFullScreenIntentRaw = false))
    }

    @Test
    fun shouldSetFullScreenIntent_atApi34_rawTrue_true() {
        assertTrue(shouldSetFullScreenIntent(sdkInt = 34, canUseFullScreenIntentRaw = true))
    }

    @Test
    fun shouldSetFullScreenIntent_aboveApi34_rawFalse_false() {
        assertFalse(shouldSetFullScreenIntent(sdkInt = 36, canUseFullScreenIntentRaw = false))
    }
}
