package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #750 Part B slice 1: shared pure video-button eligibility predicate.
 * Inputs are plain booleans (engine/state sourcing is slice 4); reason text
 * mapping stays UI-side (later slices).
 */
class VideoButtonEligibilityTest {

    private fun eligibility(has: Boolean, online: Boolean, capable: Boolean) =
        videoButtonEligibility(
            hasVideoEnabledAccount = has,
            selectedAccountOnline = online,
            selectedAccountVideoCapable = capable,
        )

    @Test
    fun noVideoEnabledAccountIsHiddenRegardlessOfSelection() {
        for (online in listOf(false, true)) {
            for (capable in listOf(false, true)) {
                val result = eligibility(has = false, online = online, capable = capable)
                assertEquals("online=$online capable=$capable", VideoButtonState.HIDDEN, result.state)
                assertNull("hidden carries no reason", result.reason)
            }
        }
    }

    @Test
    fun videoAccountWithSelectedOnlineCapableLineIsVisible() {
        val result = eligibility(has = true, online = true, capable = true)
        assertEquals(VideoButtonState.VISIBLE, result.state)
        assertNull(result.reason)
    }

    @Test
    fun videoAccountWithSelectedOfflineVideoLineIsGreyOffline() {
        val result = eligibility(has = true, online = false, capable = true)
        assertEquals(VideoButtonState.GREY, result.state)
        assertEquals(VideoButtonReason.OFFLINE, result.reason)
    }

    @Test
    fun videoAccountWithSelectedNonVideoLineIsGreyNotVideoLine() {
        // selectedAccountVideoCapable=false covers both a SIM line and a
        // non-video SIP line (the boolean's sourcing is slice 4).
        val result = eligibility(has = true, online = true, capable = false)
        assertEquals(VideoButtonState.GREY, result.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, result.reason)
    }

    @Test
    fun videoAccountWithOfflineNonVideoLineReportsNotVideoLineFirst() {
        val result = eligibility(has = true, online = false, capable = false)
        assertEquals(VideoButtonState.GREY, result.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, result.reason)
    }

    @Test
    fun fullBooleanMatrixKeepsStateReasonInvariant() {
        for (has in listOf(false, true)) {
            for (online in listOf(false, true)) {
                for (capable in listOf(false, true)) {
                    val result = eligibility(has, online, capable)
                    when (result.state) {
                        VideoButtonState.VISIBLE -> assertNull(result.reason)
                        VideoButtonState.HIDDEN -> assertNull(result.reason)
                        VideoButtonState.GREY -> assertNotNull(result.reason)
                    }
                    assertTrue(result.reason == null || result.reason in VideoButtonReason.entries)
                }
            }
        }
    }
}
