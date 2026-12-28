package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1262 owner rule (planner change 1): after ONE media-rejected outgoing
 * video invite the refusal is persisted as videoEnabled=false on the account
 * (restart-stable), the line settings Video switch turns it back on, and a
 * local video connect lifts it. No in-memory set remains as the only memory.
 *
 * A JVM source regression is used because `UnifiedCallCoordinator` needs an
 * Android runtime (precedent: CrossTransportCoordinatorOrderingTest /
 * SipFrontPromotionRepair1239Test). The pins prove the coordinator actually
 * persists through the repository at both sites, in the required guards and
 * order.
 */
class VideoRefusalPersistenceWiringTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue(
            "$label: '$first' must precede '$second'",
            firstAt < secondAt
        )
    }

    @Test
    fun recordVideoRefusedAccount_persistsVideoOffThroughRepository() {
        val record = section("private fun recordVideoRefusedAccount", "private fun liftVideoRefusedAccount")
        assertTrue(
            "unknown account must bail before any write",
            record.contains("sipAccountRepository.getAccount(accountId) ?: return")
        )
        assertTrue(
            "already-off account must not rewrite the same value",
            record.contains("if (!account.videoEnabled) return")
        )
        assertBefore(
            record, "if (!account.videoEnabled) return",
            "sipAccountRepository.saveAccount(account.copy(videoEnabled = false))",
            "guard before persist"
        )
    }

    @Test
    fun liftVideoRefusedAccount_persistsVideoOnThroughRepository() {
        val lift = section("private fun liftVideoRefusedAccount", "fun sipAccountCanOfferVideo(accountId: String?): Boolean")
        assertTrue(
            "already-on account must not rewrite the same value",
            lift.contains("if (account.videoEnabled) return")
        )
        assertBefore(
            lift, "if (account.videoEnabled) return",
            "sipAccountRepository.saveAccount(account.copy(videoEnabled = true))",
            "guard before lift"
        )
    }

    @Test
    fun onCallEnded_recordsOnlyActualMediaRefusedOutgoingVideoInvite() {
        val ended = section("val locallyEnded = !platformEnd && (cause == DisconnectCause.LOCAL", "val mediaLostEnd")
        assertBefore(
            ended, "!alreadyEnded &&",
            "SipCallTransitions.outgoingVideoInviteMediaRefused(endedInfo, reason, locallyEnded)",
            "alreadyEnded guard first"
        )
        assertBefore(
            ended, "outgoingVideoInviteMediaRefused(endedInfo, reason, locallyEnded)",
            "recordVideoRefusedAccount",
            "classification gate before record"
        )
        assertBefore(
            ended, "takeIf { it.isNotBlank() }",
            "recordVideoRefusedAccount",
            "blank account id never records"
        )
    }

    @Test
    fun onCallConnected_liftsOnlyAfterLocalVideoConnected() {
        val connected = section(
            "// Issue #1262: local video connected on this account",
            "CustomRingbackManager.stop()"
        )
        assertTrue(
            "lift must require the video call with local video on",
            connected.contains("if (updated.isVideoCall && updated.localVideoEnabled)")
        )
        assertBefore(
            connected, "updated.isVideoCall && updated.localVideoEnabled",
            "liftVideoRefusedAccount",
            "connect gate before lift"
        )
        assertBefore(
            connected, "takeIf { it.isNotBlank() }",
            "liftVideoRefusedAccount",
            "blank account id never lifts"
        )
    }

    @Test
    fun noInMemoryRefusedSetRemains() {
        assertFalse(
            "the in-memory refused set must be gone (persistence is the account)",
            source.contains("videoRefusedSipAccountIds")
        )
        assertFalse(
            "no MutableStateFlow refused set may come back",
            source.contains("_videoRefusedSipAccountIds")
        )
    }
}
