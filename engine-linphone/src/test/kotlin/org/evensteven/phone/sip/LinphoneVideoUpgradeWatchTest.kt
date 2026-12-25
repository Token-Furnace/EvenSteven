package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.sip.LinphoneVideoUpgradeWatch.Verdict

class LinphoneVideoUpgradeWatchTest {

    private fun watch() = LinphoneVideoUpgradeWatch(graceTicks = 3).apply { start("a", 0L) }

    @Test
    fun noRemoteVideoFailsExactlyOnceAfterTheGrace() {
        val watch = watch()
        assertEquals(Verdict.WAIT, watch.tick("a", 0L, running = true))
        assertEquals(Verdict.WAIT, watch.tick("a", 0L, running = true))
        assertEquals(Verdict.FAILED, watch.tick("a", 0L, running = true))
        assertEquals(Verdict.NONE, watch.tick("a", 0L, running = true))
        assertFalse(watch.isWatching("a"))
    }

    @Test
    fun aReceivedPacketLands() {
        val watch = watch()
        watch.tick("a", 0L, running = true)
        assertEquals(Verdict.LANDED, watch.tick("a", 1L, running = true))
        assertEquals(Verdict.NONE, watch.tick("a", 1L, running = true))
    }

    @Test
    fun aDecodedFrameLands() {
        val watch = watch()
        watch.onFrameDecoded("a")
        assertEquals(Verdict.LANDED, watch.tick("a", 0L, running = true))
    }

    @Test
    fun packetsFromBeforeTheAttemptDoNotCount() {
        val watch = LinphoneVideoUpgradeWatch(graceTicks = 1).apply { start("a", 40L) }
        assertEquals(Verdict.FAILED, watch.tick("a", 40L, running = true))
    }

    @Test
    fun aHeldOrStillUpdatingCallDoesNotUseUpTheGrace() {
        val watch = watch()
        repeat(10) { assertEquals(Verdict.WAIT, watch.tick("a", 0L, running = false)) }
        assertTrue(watch.isWatching("a"))
    }

    @Test
    fun cancelOwesNoVerdict() {
        val watch = watch()
        watch.cancel("a")
        assertEquals(Verdict.NONE, watch.tick("a", 0L, running = true))
    }

    // LinphoneEngine needs the native core, so its wiring is pinned in source.
    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun engineRefusesWithCameraOffThenStateThenOneNotice() {
        val body = engine.substringAfter("private fun refuseVideoUpgrade(").substringBefore("\n    }")
        val camera = body.indexOf("call.isCameraEnabled = false")
        val state = body.indexOf("emitVideoState(")
        val notice = body.indexOf("listener.onSipVideoUpgradeRejected(")
        assertTrue(camera >= 0 && camera < state && state < notice)
    }

    @Test
    fun engineNotifiesAWatchedRefusalOnlyWhileTheVerdictIsStillPending() {
        assertTrue(engine.contains("if (pendingVideoUpgradeKeys.remove(key)) {\n"))
        // #595: the no-picture check runs for every request; the old
        // remoteVideoAlreadyOn gate skipped it when the PBX had already
        // answered sendrecv before the person answered.
        assertFalse(engine.contains("if (!remoteVideoAlreadyOn) watchVideoUpgrade(key, call)"))
        assertTrue(engine.contains("watchVideoUpgrade(key, call)"))
        assertTrue(engine.substringAfter("private fun finishCall(").contains("cancelVideoUpgradeWatch(key)"))
    }

    @Test
    fun oneDecodedFrameCallbackFeedsTheStatsLogAndTheWatch() {
        val callbacks = engine.split("override fun onNextVideoFrameDecoded(")
        assertEquals(2, callbacks.size)
        val body = callbacks[1].substringBefore("\n            }")
        assertTrue(body.contains("videoFrameSeenKeys.add(key)"))
        assertTrue(body.contains("videoUpgradeWatch.onFrameDecoded(key)"))
    }

    @Test
    fun watchFailedRefusalReusesEndReasonTextLikeTheSettleVerdict() {
        val failed = engine.substringAfter("LinphoneVideoUpgradeWatch.Verdict.FAILED -> {")
            .substringBefore("LinphoneVideoUpgradeWatch.Verdict.NONE")
        // Issue #532: the silent-peer watch-FAILED refusal must reuse
        // endReasonText(call, ...) exactly like the settled StreamsRunning
        // verdict, so a 488-class rejection carries code+phrase when
        // errorInfo has them; the generic fallback stays when it does not.
        assertTrue(
            "watch-FAILED must pass endReasonText(call, \"video upgrade rejected\")",
            failed.contains("refuseVideoUpgrade(key, call, endReasonText(call, \"video upgrade rejected\"))")
        )
        assertFalse(
            "watch-FAILED must not hardcode the generic reason",
            failed.contains("refuseVideoUpgrade(key, call, \"video upgrade rejected\")")
        )
        assertTrue("fallback text preserved", failed.contains("\"video upgrade rejected\""))
    }
}
