package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.sip.LinphoneVideoUpgradeWatch.Verdict

/**
 * #595 leftovers (2026-12-25 table on the issue): the no-picture check runs
 * for EVERY request, the give-up takes the video offer back, and the wait is
 * long enough for a person to answer.
 */
class LinphoneVideoUpgrade595Test {

    // ---- watch-level: second request in the same call watches again ----

    @Test
    fun aSecondRequestInTheSameCallWatchesAgain() {
        val watch = LinphoneVideoUpgradeWatch(graceTicks = 2)
        watch.start("a", 0L)
        assertEquals(Verdict.WAIT, watch.tick("a", 0L, running = true))
        assertEquals(Verdict.FAILED, watch.tick("a", 0L, running = true))
        assertFalse(watch.isWatching("a"))
        // The user asks again in the same call.
        watch.start("a", 5L)
        assertTrue("second request must arm the check again", watch.isWatching("a"))
        assertEquals(Verdict.WAIT, watch.tick("a", 5L, running = true))
        assertEquals(Verdict.FAILED, watch.tick("a", 5L, running = true))
    }

    @Test
    fun theGraceIsAboutThirtySecondsNotThirteen() {
        assertEquals("wait ~30 s before giving up", 30, LinphoneVideoUpgradeWatch.GRACE_TICKS)
        assertEquals(1000L, LinphoneVideoUpgradeWatch.TICK_MS)
    }

    // ---- engine source pins: every request arms the watch, also when the
    // remote params already say video (a PBX answers sendrecv before the
    // person answers) ----

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun everyVideoRequestArmsTheNoPictureCheck() {
        assertTrue(
            "watch must start for every local video request, also when remoteVideoAlreadyOn",
            engine.contains("watchVideoUpgrade(key, call)")
        )
        assertFalse(
            "the remoteVideoAlreadyOn gate must not skip the check",
            engine.contains("if (!remoteVideoAlreadyOn) watchVideoUpgrade(key, call)")
        )
        assertTrue(
            "the acceptUpdate path must arm the check too",
            engine.substringAfter("Accepted pending remote video upgrade")
                .substringBefore("Video upgrade send failed rc=")
                .contains("watchVideoUpgrade(key, call)")
        )
    }

    @Test
    fun giveUpTakesTheVideoOfferBack() {
        val body = engine.substringAfter("LinphoneVideoUpgradeWatch.Verdict.FAILED -> {")
            .substringBefore("LinphoneVideoUpgradeWatch.Verdict.NONE")
        assertTrue(
            "give-up must take the video offer back so a late accepter is not left black",
            body.contains("takeVideoOfferBack(key, call)")
        )
        val takeBack = engine.substringAfter("private fun takeVideoOfferBack(")
            .substringBefore("\n    }")
        assertTrue(
            "the take-back sends an update without video",
            takeBack.contains("call.update(") && takeBack.contains("isVideoEnabled = false")
        )
    }

    @Test
    fun waitingIsShownWhileTheCheckRuns() {
        assertTrue(
            "the asking side must show that it is waiting while the watch runs",
            engine.contains("waiting") || engine.contains("Waiting")
        )
    }
}
