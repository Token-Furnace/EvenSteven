package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.sip.CauseChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #833: an unread failure never covers a ringing call, and is not lost during a running one. */
class InCallFailureBannerTest {

    private val busy = CauseChain(telecomCode = 3, sipStatus = 486, neverConnected = true)

    private fun state(primary: CallPhase, secondary: CallPhase? = null) = UnifiedCallState(
        primaryCall = UnifiedCallInfo(
            callId = "a",
            transportType = CallTransportType.SIP,
            lineId = null,
            lineLabel = "Lab",
            remoteNumber = "5550100",
            remoteName = "Lab",
            phase = primary,
            isIncoming = primary == CallPhase.INCOMING,
        ),
        secondaryCall = secondary?.let {
            SecondaryCallInfo(
                callId = "b",
                transportType = CallTransportType.CELLULAR,
                remoteName = "Lab 2",
                remoteNumber = "5550101",
                phase = it,
                lineLabel = "SIM",
            )
        },
    )

    @Test
    fun onlyAnIncomingRingHoldsTheBanner() {
        for (phase in CallPhase.entries) {
            assertEquals(phase.name, phase != CallPhase.INCOMING, InCallLogic.showsFailureBanner(busy, state(phase)))
        }
        assertFalse(InCallLogic.showsFailureBanner(busy, state(CallPhase.ACTIVE, CallPhase.INCOMING)))
        assertTrue(InCallLogic.showsFailureBanner(busy, state(CallPhase.ACTIVE, CallPhase.ON_HOLD)))
    }

    @Test
    fun noFailureOrNoCallShowsNothing() {
        assertFalse(InCallLogic.showsFailureBanner(null, state(CallPhase.ACTIVE)))
        assertFalse(InCallLogic.showsFailureBanner(CauseChain(telecomCode = 3), state(CallPhase.ACTIVE)))
        assertFalse(InCallLogic.showsFailureBanner(busy, UnifiedCallState()))
    }

    @Test
    fun bannerNeverTakesTheHeightTheControlsNeed() {
        fun room(spare: Float, up: Boolean, keypad: Boolean = false, notice: Boolean = false) =
            InCallLogic.hasRoomForFailureBanner(spare, 76f, up, keypad, notice)
        assertTrue(room(200f, up = false))
        assertFalse("not measured yet, or the screen scrolls", room(0f, up = false))
        assertFalse("End call would be cut off", room(75f, up = false))
        assertFalse(room(200f, up = false, keypad = true))
        assertFalse(room(200f, up = false, notice = true))
        // Up: its height is already taken, so what is left only has to be more than nothing.
        assertTrue(room(200f - 76f, up = true))
        assertFalse("a held call used up the rest", room(0f, up = true))
        // Shown at the limit it stays, taken away at the limit it stays away.
        assertTrue(room(124f, up = false))
        assertTrue(room(124f - 76f, up = true))
        assertFalse(room(7f + 76f, up = false))
    }
}
