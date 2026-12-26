package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1211 x #754: the settled-video-chip re-apply (accept path + watchdog tick)
 * must never overwrite a shown media-interrupted badge. The warning stays for
 * as many ticks as the interruption lasts; on recovery the badge slot restores
 * the codec label it saved when the badge was shown.
 *
 * Behavioural pins run on the real pure pieces ([MediaInterruptedBadgeSlot],
 * [SipCallTransitions.mediaInterrupted], [SipCallTransitions.applySettledVideoChip]);
 * the coordinator guard wiring itself is source-pinned (coordinator needs an
 * Android runtime), same precedent as SipMuteOrigin1178Test.
 */
class SipVideoChipInterruptedBadgeTest {

    private val coordinatorSource: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun videoInfo() = UnifiedCallInfo(
        callId = "sip-1",
        transportType = CallTransportType.SIP,
        lineId = CallLineId.Sip("acc-1"),
        lineLabel = "Office SIP",
        remoteNumber = "633",
        remoteName = "",
        isIncoming = false,
        phase = CallPhase.ACTIVE,
    ).copy(
        detailBadge = "opus / H264",
        remoteVideoEnabled = true,
        localVideoEnabled = true,
    )

    @Test
    fun interruptedBadge_survivesThreeGuardedTicks_codecLabelBackOnRecovery() {
        val slot = MediaInterruptedBadgeSlot()
        var info = videoInfo()
        val warning = "No sound from the other side"

        // Media interrupts: badge shown over the codec label (saved in slot).
        val shown = slot.show(info.callId, info.detailBadge, warning)
        info = SipCallTransitions.mediaInterrupted(info, info.callId, shown)!!
        assertEquals(warning, info.detailBadge)

        // Three watchdog ticks: the guarded chip re-apply must not overwrite.
        repeat(3) {
            if (!slot.isShownFor(info.callId)) {
                info = SipCallTransitions.applySettledVideoChip(info, info.callId, "opus / H264") ?: info
            }
            assertEquals(warning, info.detailBadge)
        }

        // Recovery: clearing the badge restores the saved codec label.
        val restore = slot.clear(info.callId, info.detailBadge)
        assertEquals("opus / H264", restore)
        info = info.copy(detailBadge = restore ?: error("slot must restore the saved codec label"))
        assertEquals("opus / H264", info.detailBadge)
    }

    @Test
    fun watchdogChipReapply_isGuardedByInterruptedBadge() {
        assertTrue(
            "watchdog chip re-apply must skip while the interrupted badge is shown",
            coordinatorSource.contains(
                "if (info.remoteVideoEnabled && !mediaInterruptedBadge.isShownFor(callKey))"
            )
        )
    }

    @Test
    fun acceptPathChip_isGuardedByInterruptedBadge() {
        assertTrue(
            "accept-path settled chip must skip while the interrupted badge is shown",
            coordinatorSource.contains(
                "if (chip != null && !mediaInterruptedBadge.isShownFor(info.callId))"
            )
        )
    }
}
