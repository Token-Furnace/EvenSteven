package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.evensteven.phone.sip.MediaHealthState
import org.junit.Test

/** #1227 follow-up: MEDIA_INTERRUPTED badges the active call; other phases untouched. */
class SipMediaInterruptedBadgeTest {

    private fun info(phase: CallPhase) = UnifiedCallInfo(
        callId = "sip-1",
        transportType = CallTransportType.SIP,
        lineId = org.evensteven.phone.model.CallLineId.Sip("acc-1"),
        lineLabel = "Office SIP",
        remoteNumber = "633",
        remoteName = "",
        isIncoming = false,
        phase = phase,
    )

    @Test
    fun interruptedBadgeLabel_rtpOnlyGetsNoSoundWords_totalAbsenceKeepsConnectionLost() {
        // #754 wording split (proposal pending shri-851 final words).
        assertEquals(
            "No sound from the other side",
            SipCallTransitions.interruptedBadgeLabel(
                rtpOnlyInterrupt = true,
                noSoundLabel = "No sound from the other side",
                connectionLostLabel = "Connection lost",
            ),
        )
        assertEquals(
            "Connection lost",
            SipCallTransitions.interruptedBadgeLabel(
                rtpOnlyInterrupt = false,
                noSoundLabel = "No sound from the other side",
                connectionLostLabel = "Connection lost",
            ),
        )
    }

    @Test
    fun badgeSlot_lifecycleShowHoldEndNextCall_noLeakNoStick() {
        // #754 F8a lifecycle (big3-rev-pbx): show -> hold(clear) -> end(reset)
        // -> next call must restore ITS OWN badge, never the dead call's.
        val slot = MediaInterruptedBadgeSlot()
        val noSound = "No sound from the other side"
        val connLost = "Connection lost"

        // Call A: codec badge "HD" overwritten by interrupted badge.
        assertEquals(noSound, slot.show("call-a", "HD", noSound))
        assertEquals(true, slot.isShownFor("call-a"))
        // Hold: pause-path clear restores the pre-interrupt badge...
        assertEquals("HD", slot.clear("call-a", noSound))
        assertEquals(false, slot.isShownFor("call-a"))
        // ...and a second clear (resume/ESTABLISHED tick) leaves things alone.
        assertEquals(null, slot.clear("call-a", "HD"))

        // Call A interrupted again, then ends while badged: watchdog stop resets.
        assertEquals(connLost, slot.show("call-a", "HD", connLost))
        slot.reset()

        // Call B (next call): its own badge "Photos" must be saved/restored,
        // never call A's "HD".
        assertEquals(noSound, slot.show("call-b", "Photos", noSound))
        assertEquals("Photos", slot.clear("call-b", noSound))

        // Even without an intervening reset, a show for a new call id starts
        // a fresh slot (no leak across calls).
        slot.show("call-a", "HD", connLost)
        slot.show("call-b", "Photos", noSound)
        assertEquals("Photos", slot.clear("call-b", noSound))

        // A stale clear for an ended call must not restore into another call.
        slot.show("call-a", "HD", noSound)
        assertEquals(null, slot.clear("call-b", "Photos"))
        assertEquals(false, slot.isShownFor("call-a"))
    }

    @Test
    fun endedWhileInterrupted_onlyEngineFirstEndDuringBadge() {
        // #1295 predicate: interrupted + watched call + NO pending local end.
        assertEquals(true, SipCallTransitions.endedWhileInterrupted(
            hasPendingLocalEnd = false,
            watchdogState = MediaHealthState.MEDIA_INTERRUPTED,
            isWatchdogCall = true,
        ))
        // User hang-up records a pending local end: never synthesized.
        assertEquals(false, SipCallTransitions.endedWhileInterrupted(
            hasPendingLocalEnd = true,
            watchdogState = MediaHealthState.MEDIA_INTERRUPTED,
            isWatchdogCall = true,
        ))
        // Secondary leg / unwatched call: watchdog state does not apply.
        assertEquals(false, SipCallTransitions.endedWhileInterrupted(
            hasPendingLocalEnd = false,
            watchdogState = MediaHealthState.MEDIA_INTERRUPTED,
            isWatchdogCall = false,
        ))
        // Established / recovering media: no reason synthesis.
        assertEquals(false, SipCallTransitions.endedWhileInterrupted(
            hasPendingLocalEnd = false,
            watchdogState = MediaHealthState.ESTABLISHED,
            isWatchdogCall = true,
        ))
        assertEquals(false, SipCallTransitions.endedWhileInterrupted(
            hasPendingLocalEnd = false,
            watchdogState = MediaHealthState.RECOVERY_IN_PROGRESS,
            isWatchdogCall = true,
        ))
    }

    @Test
    fun mediaInterrupted_badgesActiveCallOnly() {
        val active = info(CallPhase.ACTIVE)
        val badged = SipCallTransitions.mediaInterrupted(active, active.callId, "Connection lost")
        assertEquals("Connection lost", badged?.detailBadge)
        assertEquals(CallPhase.ACTIVE, badged?.phase)

        assertNull(SipCallTransitions.mediaInterrupted(info(CallPhase.DIALING), "sip-1", "Connection lost"))
        assertNull(SipCallTransitions.mediaInterrupted(info(CallPhase.ON_HOLD), "sip-1", "Connection lost"))
        assertNull(SipCallTransitions.mediaInterrupted(active, "other", "Connection lost"))
        assertNull(SipCallTransitions.mediaInterrupted(null, "sip-1", "Connection lost"))
    }
}
