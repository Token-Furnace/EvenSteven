package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1178-cell answer-cooldown tests: app-funnel cellular answers fire Telecom's
 * answer-time mute(false) policy flip synchronously inside the answer dispatch;
 * its service-wide true->false echo re-arms the genuine-unmute origin marker
 * after the answer-entry clear and before the artefact false re-deliveries on a
 * muted SIP call consume it, blessing the artefact (checker-verified defect:
 * UnifiedCallCoordinator.kt cellular branch clear :1426 precedes the flip).
 * The cooldown window eats exactly that flip echo's blessing; after the window
 * settles, genuine unmutes mark origin normally again.
 *
 * Behavioural pins live on the pure [AnswerFlipCooldown] seam (clock injected,
 * deterministic); the coordinator needs an Android runtime (precedent:
 * SipMuteSync599Test), so its wiring is pinned by deterministic source
 * regressions below. The re-delivery sequence itself remains hand-traced
 * (same disclosure level as #1195's pins).
 */
class SipMuteCellCooldown1178Test {

    private val coordinatorSource: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun section(source: String, start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    private val handler: String
        get() = section(
            coordinatorSource,
            "fun onSipTelecomMuteUpdated(callId: String, muted: Boolean)",
            "fun setSipHold"
        )

    // --------------------------------------------- AnswerFlipCooldown seam behaviour

    @Test
    fun window_armedByCellularAnswer_eatsFlipEchoBlessing() {
        AnswerFlipCooldown.settle()
        AnswerFlipCooldown.arm(1000L)
        assertTrue("window open right after arm", AnswerFlipCooldown.open(1005L))
        // the answer flip's service-wide true->false echo: artefact, marker stays down
        assertTrue("flip echo eaten while window open", AnswerFlipCooldown.echoArtefact(1006L))
        assertTrue("flip echo seen", AnswerFlipCooldown.settleReady())
        AnswerFlipCooldown.settle()
        assertFalse("window closed by settle", AnswerFlipCooldown.open(1007L))
        assertFalse("echo no longer eaten", AnswerFlipCooldown.echoArtefact(1008L))
    }

    @Test
    fun window_preFlipReDelivery_doesNotCloseBeforeFlipEcho() {
        AnswerFlipCooldown.settle()
        AnswerFlipCooldown.arm(2000L)
        // the answer's own hold of the active call re-delivers mute state BEFORE
        // the platform flip: it must not settle the window yet
        assertFalse("pre-flip delivery must not settle", AnswerFlipCooldown.settleReady())
        assertTrue("window still open pre-flip", AnswerFlipCooldown.open(2005L))
        assertTrue("flip echo still eaten pre-flip", AnswerFlipCooldown.echoArtefact(2006L))
        AnswerFlipCooldown.settle()
    }

    @Test
    fun window_expiry_backstopsLeakedWindow() {
        AnswerFlipCooldown.settle()
        AnswerFlipCooldown.arm(3000L)
        assertTrue("window open within window", AnswerFlipCooldown.open(3000L + AnswerFlipCooldown.WINDOW_MS - 1))
        assertFalse("window expired at WINDOW_MS", AnswerFlipCooldown.open(3000L + AnswerFlipCooldown.WINDOW_MS))
        // expired window: a genuine unmute echo marks origin normally again
        assertFalse("echo no longer eaten after expiry", AnswerFlipCooldown.echoArtefact(3000L + AnswerFlipCooldown.WINDOW_MS + 1))
        AnswerFlipCooldown.settle()
    }

    @Test
    fun window_racingGenuineEcho_eatenFailSafe() {
        AnswerFlipCooldown.settle()
        AnswerFlipCooldown.arm(4000L)
        // a genuine headset/system unmute racing the answer window is dropped
        // with it (fail-safe: never wrongly unmutes); re-toggle recovers
        assertTrue("racing genuine echo eaten", AnswerFlipCooldown.echoArtefact(4001L))
        assertTrue("settle ready after racing echo", AnswerFlipCooldown.settleReady())
        AnswerFlipCooldown.settle()
        assertFalse("window closed", AnswerFlipCooldown.open(4002L))
        assertFalse("later echo genuine again", AnswerFlipCooldown.echoArtefact(4003L))
        AnswerFlipCooldown.settle()
    }

    @Test
    fun window_settle_restoresGenuineMarking() {
        AnswerFlipCooldown.settle()
        AnswerFlipCooldown.arm(5000L)
        assertTrue(AnswerFlipCooldown.echoArtefact(5001L))
        AnswerFlipCooldown.settle()
        assertFalse("echo genuine after settle", AnswerFlipCooldown.echoArtefact(5002L))
        AnswerFlipCooldown.settle()
    }

    // --------------------------------------------- coordinator wiring pins

    @Test
    fun cellularAnswerEntry_armsCooldownAfterClearBeforeDispatch() {
        val branch = section(
            coordinatorSource,
            "fun answerCurrentOrById(",
            "fun declineCurrentOrById("
        )
        val armAt = branch.indexOf("AnswerFlipCooldown.arm()")
        assertTrue("cellular answer branch arms the cooldown", armAt >= 0)
        val clearAt = branch.indexOf("telecomUnmuteOrigin = null")
        assertTrue("clear site present", clearAt >= 0)
        val dispatchAt = branch.indexOf("cellularCallManager.answer(callId)")
        assertTrue("dispatch present", dispatchAt >= 0)
        assertTrue("clear precedes arm", clearAt < armAt)
        assertTrue("arm precedes the answer dispatch", armAt < dispatchAt)
    }

    @Test
    fun sipAnswerEntry_doesNotArmCooldown() {
        // SIP path untouched: the flip there precedes the answerSipCall head
        // clear, which already removes its marker before the re-deliveries.
        val answer = section(
            coordinatorSource,
            "fun answerSipCall(callId: String, withVideo: Boolean = false) {",
            "fun setSipVideoWindows"
        )
        assertFalse("SIP answer entry must not arm the cellular cooldown", answer.contains("AnswerFlipCooldown"))
    }

    @Test
    fun unmuteEcho_eatsBlessingWhileWindowOpen_beforeMarking() {
        val echo = section(
            coordinatorSource,
            "fun onInCallServiceUnmuteEcho()",
            "private fun toggleSipMute"
        )
        val guardAt = echo.indexOf("AnswerFlipCooldown.echoArtefact()")
        assertTrue("window guard present on the unmute echo", guardAt >= 0)
        val setAt = echo.indexOf("telecomUnmuteOrigin = TelecomUnmuteOrigin(")
        assertTrue("marker set site present", setAt >= 0)
        assertTrue("guard eats the blessing BEFORE marking origin", guardAt < setAt)
    }

    @Test
    fun trueEcho_stillClearsMarkerBeforeAcking() {
        val echo = section(
            coordinatorSource,
            "fun onInCallServiceMuteEcho()",
            "fun onInCallServiceUnmuteEcho()"
        )
        assertTrue("true echo still clears the marker", echo.contains("telecomUnmuteOrigin = null"))
        assertTrue("true echo still acks", echo.contains("recordTelecomMutedAck()"))
        assertFalse("true echo must not eat blessing (muted=true always applies)", echo.contains("echoArtefact"))
    }

    @Test
    fun handler_settlesWindowAfterFlipEchoBeforeConsume() {
        val primaryAt = handler.indexOf("if (info.callId != callId) return")
        assertTrue("primary-leg guard present", primaryAt >= 0)
        val closeAt = handler.indexOf("AnswerFlipCooldown.settleReady()")
        assertTrue("settle-ready close present", closeAt >= 0)
        val consumeAt = handler.indexOf("val genuineUnmute = origin != null &&")
        assertTrue("consume site present", consumeAt >= 0)
        assertTrue("close after primary guard", primaryAt < closeAt)
        assertTrue("close precedes the marker consume", closeAt < consumeAt)
        assertTrue("pre-flip deliveries keep the window open", handler.contains("settleReady()") && handler.contains("settle()"))
    }

    @Test
    fun gate_blessingStillRequiresOriginAfterWindowClosed() {
        // #599: the forward gate is now the window verdict — once the
        // answer cooldown has settled, a Telecom false on a muted SIP
        // call applies via genuine+acked or window-passed trust
        // (acked/Telecom-origin); inside the window it stays dropped.
        assertTrue(
            handler.contains("SipCallTransitions.shouldApplyTelecomUnmute(")
        )
        val applyAt = handler.indexOf("applySipMute(muted)")
        val gateAt = handler.indexOf("val apply = if (muted)")
        assertTrue("gate present", gateAt >= 0)
        assertTrue("gate must decide BEFORE applySipMute", gateAt < applyAt)
        assertTrue("suppress branch still re-pushes bounded", handler.contains("connection?.setMuted(true)"))
    }
}
