package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #595 B side (2026-12-26 planner spec): prompt expiry 25 s, accepting-side
 * watch ~10 s with take-back, timer lifecycle. Failing tests first.
 */
class LinphoneVideoUpgrade595BTest {

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun promptExpiresAfter25SecondsWithoutATap() {
        val body = engine.substringAfter("Call.State.UpdatedByRemote -> {")
            .substringBefore("Call.State.Paused -> {")
        assertTrue(
            "deferUpdate arms a prompt-expiry timer",
            body.contains("deferUpdate(") && body.contains("armVideoPromptExpiry(key)")
        )
        val helper = engine.substringAfter("private fun armVideoPromptExpiry(")
            .substringBefore("\n    }")
        assertTrue(
            "expiry waits 25 s then declines the remote video upgrade",
            helper.contains("25_000") && helper.contains("respondToRemoteVideoUpgrade(key, accept = false)")
        )
    }

    @Test
    fun tapCancelsThePromptTimer() {
        assertTrue(
            "a tap on the prompt cancels its expiry timer",
            engine.contains("cancelVideoPromptTimer(key)")
        )
    }

    @Test
    fun hangUpCancelsThePromptTimer() {
        assertTrue(
            "hang-up cancels the prompt timer",
            engine.split("private fun finishCall(").let { it.size >= 2 } &&
                engine.substringAfter("private fun finishCall(").contains("cancelVideoPromptTimer(key)")
        )
    }

    @Test
    fun aNewUpdateReplacesThePromptTimer() {
        assertTrue(
            "a new update cancels the old prompt timer before arming a new one",
            engine.substringAfter("Call.State.UpdatedByRemote -> {")
                .substringBefore("Call.State.Paused -> {")
                .contains("cancelVideoPromptTimer(key)")
        )
    }

    @Test
    fun acceptingSideWatchesTenSecondsWithTakeBack() {
        val body = engine.substringAfter("override fun respondToRemoteVideoUpgrade(")
            .substringBefore("override fun switchCamera()")
        assertTrue(
            "acceptRc == 0 starts the accepting-side watch with ~10 s grace",
            body.contains("watchVideoUpgrade(key, call, acceptSide = true)")
        )
        val failed = engine.substringAfter("LinphoneVideoUpgradeWatch.Verdict.FAILED -> {")
            .substringBefore("LinphoneVideoUpgradeWatch.Verdict.NONE")
        assertTrue("take-back stays in FAILED", failed.contains("takeVideoOfferBack(key, call)"))
    }

    @Test
    fun acceptingSideNoticeOnce() {
        val body = engine.substringAfter("override fun respondToRemoteVideoUpgrade(")
            .substringBefore("override fun switchCamera()")
        assertTrue(
            "accepting side registers the pending verdict so the notice fires once",
            body.contains("pendingVideoUpgradeKeys += key")
        )
    }

    @Test
    fun watchGraceTenOnAccept() {
        assertEquals("accepting side grace ~10 s", 10, LinphoneVideoUpgradeWatch.ACCEPT_GRACE_TICKS)
    }
}
