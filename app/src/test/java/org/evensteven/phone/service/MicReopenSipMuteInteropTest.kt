package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249 ON TOP of #1294 interop (big3 sequencing): the reopened microphone's
 * mute re-apply must go through the coordinator's single applySipMute path so
 * #1294's stamp/latch/sync discipline owns it — reopenMicCaptureOnGrant's direct
 * eng.setMute(muted) after Invoked bypassed the muted-since-ring latch arm, the
 * genuine-unmute stamp, the slot-copy sync and the Telecom-ack reset (UCC
 * interop report). PASS that matters — muted caller never heard after a SIM call
 * or a microphone reopen: the reopen leg is pinned here (mute preserved through
 * reopen via applySipMute; stamp/latch intact). RED on the pre-interop stack ->
 * GREEN with the interop change.
 */
class MicReopenSipMuteInteropTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val reopenSeam: String
        get() = coordinator.substringAfter("fun reopenMicCaptureOnGrant").substringBefore("fun micReopenReset")

    private val applyBody: String
        get() = coordinator.substringAfter("private fun applySipMute(muted: Boolean)").substringBefore("fun onSipTelecomMuteUpdated")

    @Test
    fun reopenReapplyRoutesThroughApplySipMuteOneMutePath() {
        assertTrue(
            "the reopen's mute re-apply must funnel through applySipMute (one mute path)",
            reopenSeam.contains("applySipMute(muted, reapplyEngineEvenWhenEqual = true)")
        )
        assertFalse(
            "no direct engine mute re-apply inside the reopen seam",
            reopenSeam.contains("eng?.setMute(muted)")
        )
    }

    @Test
    fun reopenReapplyRidesInvokedOnlyAfterEngineReopen() {
        val reopenAt = reopenSeam.indexOf("eng.reopenMicCapture(callId)")
        val invokedAt = reopenSeam.indexOf("result is MicReopenResult.Invoked")
        val applyAt = reopenSeam.indexOf("applySipMute(muted")
        assertTrue("engine reopen present", reopenAt >= 0)
        assertTrue("Invoked gate present", invokedAt > reopenAt)
        assertTrue("mute re-apply only after Invoked", applyAt > invokedAt)
    }

    @Test
    fun applySipMuteEqualReopenRedriveKeepsStampLatchSyncSites() {
        // #1294 discipline sites inside the single apply path must survive the
        // interop routing (latch arm while a SIM call rings, single-site unmute
        // stamp, D2 slot-copy sync) — the reopen re-apply rides them.
        assertTrue(applyBody.contains("mutedSinceRingSipCallIds = mutedSinceRingSipCallIds + updated.callId"))
        assertTrue(applyBody.contains("sipLastUnmuteApplyAtMs[updated.callId] = SystemClock.elapsedRealtime()"))
        assertTrue(applyBody.contains("syncSipSlotMuteCopies(updated.isMuted)"))
        assertTrue(
            "equal reopen re-apply must re-drive the engine through the same site",
            applyBody.contains("reapplyEngineEvenWhenEqual")
        )
    }
}
