package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-contract for #595 R1 (Linphone acceptUpdate rc ignored).
 *
 * LinphoneEngine cannot be instantiated on the host JVM (native Linphone core
 * is constructed in the engine constructor), and there is no fake-Core/Call
 * seam in this repo. This test therefore pins the production source
 * invariants (precedent: ConferenceCapabilityContractTest,
 * LinphoneSocksTurnContractTest). It is intentionally RED on the unfixed
 * base and GREEN after the minimal fix.
 */
class LinphoneAcceptUpdateContractTest {

    private fun readRepoFile(relativePath: String): String = listOf(
        File(relativePath),
        File("app/$relativePath"),
    ).first { it.exists() }.readText()

    private fun linphone(): String =
        readRepoFile("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")

    @Test
    fun setVideoEnabledPendingRemoteUpgradeCapturesAcceptUpdateRcAndBranches() {
        val src = linphone()
        val anchor = "val pendingRemoteVideoUpgrade = enabled &&"
        val start = src.indexOf(anchor)
        assertTrue("missing pendingRemoteVideoUpgrade anchor", start >= 0)
        // window covers the pending-remote-upgrade branch through the end of the
        // surrounding if/else (up to the post-branch cancel line).
        val end = src.indexOf("if (!enabled) pendingVideoUpgradeKeys.remove(key)", start)
        assertTrue("missing post-branch anchor", end > start)
        val window = src.substring(start, end)

        // (a) rc captured and checked before any success-shaped mutation/log.
        assertTrue("acceptUpdate rc must be captured", window.contains("val acceptRc = call.acceptUpdate(params)"))
        assertTrue("acceptUpdate rc must be compared to 0", window.contains("if (acceptRc == 0)"))
        // success path still present on rc==0
        assertTrue(window.contains("pendingVideoUpgradeKeys += key"))
        assertTrue(window.contains("log(\"Accepted pending remote video upgrade\")"))

        // (b) failure branch logs rc and surfaces rejection; must NOT arm pending / claim accepted.
        assertTrue("failure must log rc with existing token shape", window.contains("log(\"Video upgrade send failed rc=\$acceptRc\")"))
        assertTrue(
            "failure must surface onSipVideoUpgradeRejected with existing reason",
            window.contains("listener.onSipVideoUpgradeRejected(key, \"video upgrade could not be sent\")"),
        )
        // The raw discarded call must be gone (rc must be captured, not discarded).
        assertFalse(
            "discarded acceptUpdate call must not remain",
            window.contains("\n                call.acceptUpdate(params)\n"),
        )

        // Ordering: the rc check appears before the success log.
        val rcCheck = window.indexOf("if (acceptRc == 0)")
        val successLog = window.indexOf("log(\"Accepted pending remote video upgrade\")")
        assertTrue(rcCheck in 0 until successLog)
    }

    @Test
    fun respondToRemoteVideoUpgradeCapturesAcceptUpdateRcAndBranches() {
        val src = linphone()
        val start = src.indexOf("override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean)")
        assertTrue("missing respondToRemoteVideoUpgrade", start >= 0)
        val end = src.indexOf("override fun switchCamera()", start)
        assertTrue("missing switchCamera anchor", end > start)
        val window = src.substring(start, end)

        // (a) rc captured and branched.
        assertTrue(window.contains("val acceptRc = call.acceptUpdate(params)"))
        assertTrue(window.contains("if (acceptRc == 0)"))

        // rc==0 preserves existing success log shape.
        assertTrue(window.contains("Remote video upgrade \${if (accept) \"accepted\" else \"declined\"}"))

        // (b) failure: honest log with rc, no accepted/declined claim; accept-failure surfaces rejection.
        assertTrue(window.contains("Video upgrade \${if (accept) \"accept\" else \"decline\"} failed rc=\$acceptRc"))
        assertTrue(window.contains("if (accept)"))
        assertTrue(window.contains("listener.onSipVideoUpgradeRejected(key, \"video upgrade could not be sent\")"))

        // The raw discarded call must be gone (rc must be captured, not discarded).
        assertFalse(
            "discarded acceptUpdate call must not remain",
            window.contains("\n            call.acceptUpdate(params)\n"),
        )

        // Derived-state emit still present (kept on both paths).
        assertTrue(window.contains("emitVideoState(key, call, incomingVideoOffer = false)"))
    }

    @Test
    fun nonVideoUpdatedByRemoteAcceptUpdateLeftUntouched() {
        val src = linphone()
        // L2204 scope note: this is a non-video codec/renegotiation accept; the
        // task explicitly scoped it as "state in FINDINGS whether in scope..." and
        // not to expand without justification. Pin it unchanged to prove no scope creep.
        assertTrue(
            "L2204 non-video acceptUpdate(null) must remain untouched",
            src.contains("runCatching { call.acceptUpdate(null) }"),
        )
    }
}
