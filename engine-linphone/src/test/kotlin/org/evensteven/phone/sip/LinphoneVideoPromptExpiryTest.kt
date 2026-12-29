package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression for a prompt timer surviving a successful accept through the video toggle. */
class LinphoneVideoPromptExpiryTest {
    private val source = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    private fun toggleWindow(): String {
        val start = source.indexOf("override fun setVideoEnabled(key: String, enabled: Boolean)")
        assertTrue("missing setVideoEnabled", start >= 0)
        val end = source.indexOf("override fun respondToRemoteVideoUpgrade(", start)
        assertTrue("missing respondToRemoteVideoUpgrade after setVideoEnabled", end > start)
        return source.substring(start, end)
    }

    @Test
    fun acceptedPendingRemoteOfferCancelsPromptOnlyAfterAcceptUpdateSucceeds() {
        val toggle = toggleWindow()
        val branchStart = toggle.indexOf("if (pendingRemoteVideoUpgrade) {")
        assertTrue("missing pending-remote-offer branch", branchStart >= 0)
        val branch = toggle.substring(branchStart)
        val successStart = branch.indexOf("if (acceptRc == 0) {")
        assertTrue("missing successful acceptUpdate branch", successStart >= 0)
        val successEnd = branch.indexOf("                } else {", successStart)
        assertTrue("missing failed acceptUpdate branch delimiter", successEnd > successStart)
        val failureStart = successEnd + "                } else {".length
        val failureEnd = branch.indexOf("            } else {", failureStart)
        assertTrue("missing end of pending-remote-offer branch", failureEnd > failureStart)
        val success = branch.substring(successStart, successEnd)
        val failure = branch.substring(failureStart, failureEnd)

        val cancel = success.indexOf("cancelVideoPromptTimer(key)")
        val watch = success.indexOf("watchVideoUpgrade(key, call)")
        assertTrue("successful pending-offer acceptance must cancel its prompt expiry", cancel >= 0)
        assertTrue("cancel the prompt before starting the accepting-side watch", watch > cancel)
        assertFalse("failed acceptUpdate must retain the prompt expiry", failure.contains("cancelVideoPromptTimer(key)"))
    }

    @Test
    fun promptExpiryStillDeclinesAndEachNewOfferRearmsItsOwnTimer() {
        val start = source.indexOf("private fun armVideoPromptExpiry(key: String)")
        assertTrue("missing armVideoPromptExpiry", start >= 0)
        val end = source.indexOf("private fun cancelVideoPromptTimer(key: String)", start)
        assertTrue("missing cancelVideoPromptTimer after armVideoPromptExpiry", end > start)
        val arm = source.substring(start, end)
        assertTrue("prompt expiry duration changed", arm.contains("mainHandler.postDelayed(task, 25_000)"))
        assertTrue("expiry must still answer with a decline", arm.contains("respondToRemoteVideoUpgrade(key, accept = false)"))
        assertTrue("arming a later offer replaces the earlier timer", arm.contains("cancelVideoPromptTimer(key)"))
    }
}
