package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750 Part B follow-up (C1 + B2), landed as its own small PR on top of
 * the Part B coordinator/engine KEEP:
 *
 * C1 - a #840 slot-loss rebuild must carry the lost slot's last published
 * videoEnabled (the INVITE/dial verdict the call itself published) instead of
 * live-reading the account repository, which a mid-call Settings edit flips:
 * switch edited off on a live video call must keep published videoEnabled=true
 * (picture not stopped), edited on must keep the INVITE verdict.
 *
 * B2 - the remote video offer auto-decline is sent once per offer epoch even
 * when the engine re-reports incomingVideoOffer=true (retransmit); a second
 * report of the same epoch must not send a second decline.
 *
 * The coordinator needs an Android runtime, so its wiring is pinned from
 * source (precedent: VideoAccountSwitchTest); the latch itself is pure and
 * runs here.
 */
class VideoSwitchFollowupTest {

    private fun source(path: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$path"),
        File("app/src/main/java/org/evensteven/phone/$path")
    ).first { it.exists() }.readText()

    private val coordinator = source("service/UnifiedCallCoordinator.kt")

    // ------------------------------------------------------------- B2 pure latch

    @Test
    fun autoDeclineLatch_sendsOncePerOfferEpoch_evenWhenEngineRereportsSameOffer() {
        var latch = SipCallTransitions.OfferDeclineLatch()
        var send: Boolean

        // Offer epoch 1, first report: the decline goes out once.
        latch.report(incomingVideoOffer = true, shouldDecline = true).let {
            send = it.first
            latch = it.second
        }
        assertTrue("first report same epoch must send the decline", send)
        assertTrue(latch.declined)

        // Retransmits of the SAME epoch: no second decline, latch stays armed.
        repeat(3) {
            latch.report(incomingVideoOffer = true, shouldDecline = true).let {
                send = it.first
                latch = it.second
            }
            assertFalse("retransmit same epoch must not re-decline", send)
            assertTrue("latch must stay armed for the epoch", latch.declined)
        }

        // The offer is withdrawn: the epoch ends and the latch re-arms.
        latch.report(incomingVideoOffer = false, shouldDecline = false).let {
            send = it.first
            latch = it.second
        }
        assertFalse(send)
        assertFalse("offer withdrawn must reset the latch", latch.declined)

        // A genuinely NEW offer epoch is declined once more - once per epoch.
        latch.report(incomingVideoOffer = true, shouldDecline = true).let {
            send = it.first
            latch = it.second
        }
        assertTrue("new offer epoch must decline once", send)
        latch.report(incomingVideoOffer = true, shouldDecline = true).let {
            send = it.first
            latch = it.second
        }
        assertFalse("second report of the new epoch must not re-decline", send)
    }

    @Test
    fun autoDeclineLatch_switchOnReportsNeverArmADeclineThatWasNotSent() {
        var latch = SipCallTransitions.OfferDeclineLatch()
        var send: Boolean
        // Switch-on reports of an offer: no decline, latch stays disarmed.
        repeat(2) {
            latch.report(incomingVideoOffer = true, shouldDecline = false).let {
                send = it.first
                latch = it.second
            }
            assertFalse(send)
            assertFalse("switch-on report must not arm the latch", latch.declined)
        }
        // The switch-off verdict on the same epoch still declines exactly once.
        latch.report(incomingVideoOffer = true, shouldDecline = true).let {
            send = it.first
            latch = it.second
        }
        assertTrue("switch-off verdict must decline once", send)
        latch.report(incomingVideoOffer = true, shouldDecline = true).let {
            send = it.first
            latch = it.second
        }
        assertFalse("retransmit after the decline must not re-decline", send)
    }

    // ------------------------------------------------- B2 wiring pin (handler)

    @Test
    fun autoDeclineWiring_sendsOncePerOfferEpoch() {
        val handler = coordinator.substringAfter("override fun onCallVideoStateChanged(")
            .substringBefore("override fun onSipCameraNotWorking")
        assertTrue(
            "the engine decline must be guarded by the per-call offer-epoch latch",
            handler.contains("if (sendDecline) engine?.respondToRemoteVideoUpgrade(callKey, false)")
        )
        assertTrue("the latch must reset when the offer flag reports false", handler.contains("offerDeclineLatches.remove(callKey)"))
        assertTrue("the decline decision itself must stay unguarded", handler.contains("shouldDeclineVideoOffer(info, incomingVideoOffer)"))
    }

    // ------------------------------------------------- C1 wiring pins (rebuild)

    @Test
    fun slotLossRebuild_carriesPublishedVideoEnabledInsteadOfLiveAccountRead() {
        val rebuild = coordinator.substringAfter("private fun rebuildSipCallInfo(")
            .substringBefore("private fun publishSipCall")
        assertTrue(
            "rebuild must carry the lost slot's last published videoEnabled",
            rebuild.contains("lastPublishedVideoEnabled[callKey] ?: false")
        )
        assertFalse(
            "rebuild must not live-read the account repository for the video verdict",
            rebuild.contains("account?.videoEnabled")
        )
        // The dial pin is stashed when the outgoing call publishes.
        assertTrue(
            coordinator.contains("lastPublishedVideoEnabled[outgoingInfo.callId] = outgoingInfo.videoEnabled")
        )
        // The INVITE verdict is stashed when the incoming call publishes.
        assertTrue(
            coordinator.contains("lastPublishedVideoEnabled[callKey] = callInfo.videoEnabled")
        )
        // Every funnel publish keeps the pin current.
        assertTrue(
            coordinator.substringAfter("private fun publishSipCall(")
                .substringBefore("private fun sipRingAccountKey")
                .contains("lastPublishedVideoEnabled[callId] = info.videoEnabled")
        )
        // Per-call state dies with the call.
        assertTrue(coordinator.contains("lastPublishedVideoEnabled.remove(callKey)"))
    }
}
