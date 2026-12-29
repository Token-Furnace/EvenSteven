package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249mic suggestion 2 failing-first pins: Invoked alone never clears the
 * notice any more — the reopen lever arms a host-side sound-count watch, and
 * the notice clears only after microphone sound was counted (flow PROVEN).
 * No sound within the window keeps the notice (UNRESOLVED) and retries the
 * reopen lever ONCE; still no sound resolves DEAD (Option-B honest card), but
 * the watcher continues so later counted sound can promote the flow to PROVEN.
 * RED on the stacked head -> GREEN with the fix.
 */
class MicReopenSoundWatchTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val seam: String
        get() = coordinator.substringAfter("fun reopenMicCaptureOnGrant").substringBefore("fun micReopenReset")

    @Test
    fun invokedReopenArmsSoundCountWatchInsideSeam() {
        assertTrue(
            "Invoked must arm the sound-count watch",
            seam.contains("armReopenSoundWatch(callId)")
        )
        val invokedAt = seam.indexOf("result is MicReopenResult.Invoked")
        val armAt = seam.indexOf("armReopenSoundWatch(callId)")
        assertTrue("watch arms only after Invoked", invokedAt >= 0 && armAt > invokedAt)
    }

    @Test
    fun refusedReopenArmsSoundCountWatchToo() {
        assertTrue(
            "a refused reopen must also arm the sound-count watch (stale-refusal clear)",
            seam.substringAfter("armReopenSoundWatch(callId)").contains("armReopenSoundWatch(callId)")
        )
    }

    @Test
    fun soundWatchSamplesEngineStatsAndCountsAdvancingUplink() {
        val watch = coordinator.substringAfter("private suspend fun reopenSoundWatchLoopInner")
        assertTrue("watch ticks at the media sampler cadence", watch.contains("MediaHealthMonitor.SAMPLE_INTERVAL_MS"))
        assertTrue("watch reads engine call stats", watch.contains("engine?.getCallStats(callId)"))
        assertTrue(
            "counting delegates to the pure production core",
            watch.contains("ReopenSoundCount.observe(st")
        )
        assertTrue(
            "sound proven needs sustained ticks passed to the core (burst filter)",
            watch.contains("REOPEN_SOUND_ADVANCE_TICKS")
        )
        assertTrue(
            "interruptions reset to a fresh baseline in the watch",
            watch.contains("ReopenSoundCount.observe(st, interrupted = true")
        )
    }

    @Test
    fun soundWatchPausesWhileHeldOrMutedAndRetriesReopenOnce() {
        val watch = coordinator.substringAfter("private suspend fun reopenSoundWatchLoopInner")
        assertTrue("held pauses the window", watch.contains("info.isOnHold"))
        assertTrue("pending hold pauses the window", watch.contains("info.holdPending"))
        assertTrue("deliberate mute pauses the window", watch.contains("info.isMuted"))
        assertTrue("paused time extends the deadline", watch.contains("deadline += sampleAt - lastSampleAt"))
        assertTrue("retry-reopen once after window expiry", watch.contains("micReopenRetried.add(callId)"))
        assertTrue("retry re-runs the reopen lever", watch.contains("reopenMicCaptureOnGrant(callId)"))
        assertTrue("retried once only", watch.contains("!retried"))
    }

    @Test
    fun soundWatchResolvesProvenDeadAndResetsWithPermissionLoss() {
        val watch = coordinator.substringAfter("private suspend fun reopenSoundWatchLoopInner")
        assertTrue("proven resolves PROVEN", watch.contains("MicReopenFlow.PROVEN"))
        assertTrue("unproven resolves DEAD", watch.contains("MicReopenFlow.DEAD"))
        assertTrue("DEAD keeps sampling until sound is proven", watch.contains("if (dead || sampleAt < deadline) continue"))
        assertTrue("retry refusal marks DEAD and continues watching", watch.contains("resolveReopenFlow(MicReopenFlow.DEAD, callId)\n                    dead = true\n                    continue"))
        assertTrue("window expiry marks DEAD without ending the watcher", watch.contains("resolveReopenFlow(MicReopenFlow.DEAD, callId)\n            dead = true"))
        assertTrue("watch unresolved state exists", coordinator.contains("MicReopenFlow.UNRESOLVED"))
        assertTrue(
            "permission loss forgets the retry (revoke->grant re-opens once more)",
            coordinator.substringAfter("fun micReopenReset").contains("micReopenRetried.remove(callId)")
        )
    }

    @Test
    fun noticeDecisionsTakeTheFlowState() {
        val decisions: String = listOf(
            File("src/main/java/org/evensteven/phone/ui/incall/MicNoticeDecisions.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/incall/MicNoticeDecisions.kt")
        ).first { it.exists() }.readText()
        assertTrue(
            "decisions gate on the flow state",
            decisions.contains("flow: MicReopenFlow")
        )
        assertTrue("refusal or DEAD flow shows the Option-B card", decisions.contains("reopen == MicReopenOutcome.REFUSED || flow == MicReopenFlow.DEAD"))
        assertTrue("PROVEN flow clears the Option-B card", decisions.contains("if (flow == MicReopenFlow.PROVEN) return false"))
        assertTrue("refusal keeps the honest card while flow is unresolved", decisions.contains("reopen == MicReopenOutcome.REFUSED || flow"))
    }

    @Test
    fun activityReadsFlowAtRootScopeAndPassesIt() {
        val activity: String = listOf(
            File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
        ).first { it.exists() }.readText()
        assertTrue(
            "activity subscribes the coordinator flow at root scope",
            activity.contains("micReopenFlow.collectAsState()")
        )
        assertTrue(
            "decisions receive the flow state",
            activity.contains("micReopenOutcomeFor(primary), micReopenFlowState")
        )
    }
}
