package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review #1488: duplicate loss-driven ends must be deduplicated against the
 * pending own-network-loss grace while explicit endings still process at
 * once (UnifiedCallCoordinator.onCallEnded fell through to finalize when the
 * call key was already pending). Host-side wiring pins on the coordinator
 * source; the behavioural service counts are pinned by
 * GraceDedupBoundaryInstrumentedTest on an Android runtime.
 *
 * RED on the reviewed head 58a30a9: the dedup branch is absent.
 */
class GraceDedupWiringTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun duplicateLossDrivenEndWhilePendingIsDeduplicatedNotFinalizedEarly() {
        assertTrue(
            "duplicate loss-driven end while pending must return without finalizing",
            source.contains("if (lossDriven && info?.isIncoming == true && info.phase == CallPhase.INCOMING) {")
        )
        assertTrue(
            "dedup branch must sit on the pending-key path",
            source.contains("} else if (pendingGraceIncomingEnds.containsKey(callKey)) {")
        )
    }

    @Test
    fun explicitEndingWhilePendingCancelsPendingGraceEnd() {
        assertTrue(
            "explicit ending cancels the pending grace end so it cannot fire late",
            source.contains("pendingGraceIncomingEnds.remove(callKey) // explicit: pending grace end cancelled")
        )
    }

    @Test
    fun graceCoroutinePeekKeepsPendingEntryVisibleForDedup() {
        assertTrue(
            "coroutine must peek so the pending entry stays visible the whole wait",
            source.contains("val held = pendingGraceIncomingEnds[callKey] ?: return@launch")
        )
        assertTrue(
            "expiry post must stay atomic against cancellation",
            source.contains("if (pendingGraceIncomingEnds[callKey] !== held) return@launch")
        )
    }

    @Test
    fun ringingLimitCleanupRunsBeforeGraceCanReturnEarly() {
        val callback = source.indexOf("override fun onCallEnded(callKey: String, reason: String) {")
        val consume = source.indexOf("val appEndedRingingLimit = firedRingingLimitKeys.consume(callKey)", callback)
        val standDown = source.indexOf("standDownRingingLimit(callKey)", callback)
        val grace = source.indexOf("// #1241 own-network-loss grace:", callback)
        assertTrue("callback marker must exist", callback >= 0)
        assertTrue("ringing-limit marker must be consumed at callback entry", consume > callback)
        assertTrue("ringing limit must stand down before any grace early return", standDown > consume && grace > standDown)
    }

    @Test
    fun sipEndRequestsPeekDoesNotConsumePendingEnd() {
        val endSource: String = listOf(
            File("src/main/java/org/evensteven/phone/service/SipEndRequests.kt"),
            File("app/src/main/java/org/evensteven/phone/service/SipEndRequests.kt"),
        ).first { it.exists() }.readText()
        assertTrue(
            "peek must read without consuming",
            endSource.contains("fun peek(id: String): Ended? = pending[id]?.let { Ended(it.cause, it.reasonText, it.platformEnd) }")
        )
    }
}
