package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1239 repair (lane issues-b): slot-sequence pins for the promotion repairs.
 *
 * A JVM source regression is used because `UnifiedCallCoordinator` needs an
 * Android runtime and this module only ships JUnit for host tests (precedent:
 * CrossTransportCoordinatorOrderingTest / SipMuteSync599Test). The pins drive
 * the slot sequence itself: the merge-staging pair across promotion, the
 * #1064 mute/captions/audio carryovers in promotion order, and the front-leg
 * ON_HOLD promotion hooks the PR head left unhooked. RED on the PR head
 * dd71e0581 (every pin below fails there), GREEN after the repair.
 */
class SipFrontPromotionRepair1239Test {

    private val coordinatorSource: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        coordinatorSource.substringAfter(start).substringBefore(end)

    private fun assertOrder(text: String, first: String, second: String, label: String) {
        val firstAt = text.indexOf(first)
        val secondAt = text.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    // ------------------------------------------------------------- DEFECT A

    @Test
    fun mergeTileEvaluatesTheStagedPairInPlannerOrderAfterPromotion() {
        val tile = section(
            "Issue #59 Bug A: nothing ever set canMerge=true",
            ".stateIn("
        )
        assertTrue(
            "canMerge tile must consult the staged-order merge action",
            tile.contains("mergeActionInStagedOrder() == MergeAction.SIP_MERGE_READY")
        )
        assertOrder(
            tile, "engine?.canConference() == true", "mergeActionInStagedOrder()", "tile conference gate"
        )
    }

    @Test
    fun mergeConferenceRefusesOnlyAfterStagedOrderPlan() {
        val merge = section(
            "if (primary.transportType == CallTransportType.SIP) {",
            "val transportName = primary.transportType.name"
        )
        assertTrue(
            "mergeConference must plan through the staged-order action",
            merge.contains("val action = mergeActionInStagedOrder()")
        )
        assertOrder(
            merge,
            "mergeActionInStagedOrder()",
            "mergeConference refused: transport=",
            "refuse log must come after the staged-order plan"
        )
        assertOrder(
            merge,
            "action != MergeAction.SIP_MERGE_READY",
            "eng.mergeIntoConference(",
            "merge proceeds only when the staged pair is MERGE_READY"
        )
    }

    @Test
    fun stagedOrderReordersTheHeldStagedSecondaryFirst() {
        val helper = section("private fun mergeActionInStagedOrder()", "private fun maybePromoteSecondary")
        assertTrue(
            "staged-id-equal-front must fall back to slot order",
            helper.contains("stagedId == front.callId) return slotOrder()")
        )
        assertOrder(
            helper,
            "sipMergeDescriptor(staged)",
            "sipMergeDescriptor(other)",
            "staged leg must be planned first"
        )
        assertTrue(
            "unknown staged id must fall back to slot order",
            helper.contains("?: return slotOrder()")
        )
    }

    @Test
    fun userSwapCancelsMergeStagingMarker() {
        val swap = section(
            "UnifiedCallActionPlanner.SwapAction.SIP_SWAP -> {",
            "UnifiedCallActionPlanner.SwapAction.FLIP_RINGING_FRONT ->"
        )
        assertOrder(
            swap,
            "mergeStagedPrimaryCallId = null",
            "#1056: SIP+SIP swap",
            "a user swap must cancel merge staging before acting (#1064)"
        )
    }

    @Test
    fun promotionIsNotExemptedByMergeStaging() {
        // Scenario (a) preserved: End/Hold/Mute must still retarget to the
        // talking call while a merge is staged, so maybePromoteSecondary must
        // not early-return on the staging marker.
        val promote = section("private fun maybePromoteSecondary", "private fun updateSipCallById")
        assertFalse(
            "promotion must not be exempted by the staging marker",
            promote.contains("mergeStagedPrimaryCallId")
        )
        assertTrue(
            "second-call connect still promotes",
            section("override fun onCallConnected(", "override fun onCallEnded").contains("maybePromoteSecondary(updated)")
        )
    }

    // ------------------------------------------------------------- DEFECT B

    @Test
    fun promotionCarriesMuteCaptionsAndAudioDevicesIn1064Order() {
        val promote = section("private fun maybePromoteSecondary", "private fun updateSipCallById")
        assertTrue("mute must carry over", promote.contains("copy(isMuted = primary.isMuted)"))
        assertOrder(
            promote,
            "captionPipelines[updatedSecondary.callId]?.setNearMuted(primary.isMuted)",
            "_sipActiveCall.value = promoted",
            "captions gate must close before the promoted slot publishes"
        )
        assertOrder(
            promote,
            "_sipSecondaryLeg.value = primary",
            "onAudioDevicesChanged()",
            "audio devices re-read after the slot swap"
        )
        assertOrder(
            promote,
            "onAudioDevicesChanged()",
            "SipForegroundService.showOngoingCallNotification(appContext, promoted)",
            "#1064 order: audio devices before notification"
        )
        assertTrue(
            "notification must name the promoted front",
            promote.contains("showOngoingCallNotification(appContext, promoted)")
        )
        assertTrue(
            "watchdog moves to the promoted call",
            promote.contains("startMediaWatchdog(updatedSecondary.callId)")
        )
    }

    @Test
    fun survivorPromotionCarriesMuteAndCaptionGate() {
        val survivor = section(
            "// Promote surviving secondary SIP leg to primary",
            "// #449: no SIP leg survives"
        )
        assertTrue("survivor must carry the ended front's mute", survivor.contains("copy(isMuted = info.isMuted)"))
        assertOrder(
            survivor,
            "captionPipelines[promoted.callId]?.setNearMuted(promoted.isMuted)",
            "_sipSecondaryLeg.value = null",
            "captions gate before the survivor slot clears"
        )
    }

    // ------------------------------------------------------------- DEFECT C

    @Test
    fun primaryBranchHooksPromotionAfterFrontPublish() {
        val update = section("private fun updateSipCallById", "private fun clearSipActiveCall")
        val primary = update.substringAfter("val primary = _sipActiveCall.value")
        assertOrder(
            primary,
            "_sipActiveCall.value = updated",
            "maybePromoteSecondary(it)",
            "front-leg publish must hook promotion before returning"
        )
        assertOrder(
            primary,
            "maybePromoteSecondary(it)",
            "return true",
            "hook inside the primary branch"
        )
    }

    @Test
    fun onCallConnectedElseBranchHooksPromotionBeforeNotifyGuard() {
        val connected = section("override fun onCallConnected(", "override fun onCallEnded")
        val elseBranch = connected.substringAfter("} else {").substringBefore("startMediaWatchdog(callKey)")
        assertTrue(
            "else branch must hook promotion",
            elseBranch.contains("_sipSecondaryLeg.value?.let { maybePromoteSecondary(it) } == true")
        )
        assertOrder(
            elseBranch,
            "maybePromoteSecondary(it) } == true",
            "if (!promoted) {",
            "notify/watchdog only when no promotion happened"
        )
    }
}
