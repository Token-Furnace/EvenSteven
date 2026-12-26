package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #747 counter-join receive notification wiring (lane cellular).
 *
 * JVM source regression because [UnifiedCallCoordinator] needs an Android
 * runtime (precedent: CrossTransportCoordinatorOrderingTest). Pins prove the
 * coordinator feeds the join notification policy from the incoming-message
 * announce path, in the required order, and leaves the thread-on-screen and
 * non-SIP/non-incoming paths unchanged.
 */
class JoinNotificationWiringTest {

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
    fun announceIncomingMessage_computesJoinedBodyBeforeShowingNotification() {
        // Order pin: the notification body is resolved through the join policy
        // helper BEFORE the foreground notification is shown, so a completed
        // set's joined text (not the raw piece) is what the user sees.
        val announce = section(
            "fun announceIncomingMessage(saved: VoipMessage, unsaved: Boolean = false)",
            "private fun notificationBodyFor(saved: VoipMessage)"
        )
        assertBefore(
            announce,
            "val body = notificationBodyFor(saved)",
            "SipForegroundService.showIncomingMessageNotification(",
            "announceIncomingMessage body-before-notify"
        )
    }

    @Test
    fun announceIncomingMessage_passesPolicyResultBodyToNotification() {
        // Wiring pin: the local `body` (computed via notificationBodyFor, which
        // delegates to JoinNotificationPolicy) is the value handed to the
        // notification as `body = body` -- not saved.body.
        val announce = section(
            "fun announceIncomingMessage(saved: VoipMessage, unsaved: Boolean = false)",
            "private fun notificationBodyFor(saved: VoipMessage)"
        )
        assertTrue(
            "announceIncomingMessage must compute body via notificationBodyFor",
            announce.contains("val body = notificationBodyFor(saved)")
        )
        assertTrue(
            "announceIncomingMessage must pass the computed body to the notification",
            announce.contains("body = body,")
        )
        // The raw saved.body is not passed directly as the notification body.
        assertTrue(
            "announceIncomingMessage must not pass saved.body directly to the notification",
            !announce.contains("body = saved.body")
        )
    }

    @Test
    fun notificationBodyFor_delegatesToJoinPolicy_andKeepsProviderTokenRouteBodyUnchanged() {
        // Transport/direction gate pin: only an incoming SIP_SIMPLE message is
        // resolved through JoinNotificationPolicy; provider/token-route (or any
        // non-SIP_SIMPLE / non-INCOMING) message returns saved.body unchanged.
        val bodyFor = section(
            "private fun notificationBodyFor(saved: VoipMessage): String",
            "override fun onSipMessageStateChanged"
        )
        assertTrue(
            "notificationBodyFor must gate on SIP_SIMPLE transport",
            bodyFor.contains("saved.transport != VoipMessageTransport.SIP_SIMPLE")
        )
        assertTrue(
            "notificationBodyFor must gate on INCOMING direction",
            bodyFor.contains("saved.direction != VoipMessageDirection.INCOMING")
        )
        assertTrue(
            "notificationBodyFor must return saved.body unchanged for gated-out messages",
            bodyFor.contains("return saved.body")
        )
        assertTrue(
            "notificationBodyFor must delegate SIP incoming rows to JoinNotificationPolicy",
            bodyFor.contains("JoinNotificationPolicy.notificationBody(saved, rows)")
        )
        // The unchanged-body early return must come before the policy lookup.
        assertBefore(
            bodyFor,
            "return saved.body",
            "JoinNotificationPolicy.notificationBody(saved, rows)",
            "notificationBodyFor gate-before-policy"
        )
    }

    @Test
    fun threadOnScreen_marksReadInOnScreenBranchBeforeNotificationBranch() {
        // Thread-on-screen pin: when the thread is active, markThreadRead runs
        // inside the on-screen branch and the notification branch is the else
        // arm -- so an on-screen arrival is marked read and never notified.
        // markThreadRead must appear before the notification-show call in the
        // method (it lives in the earlier if-branch).
        val announce = section(
            "fun announceIncomingMessage(saved: VoipMessage, unsaved: Boolean = false)",
            "private fun notificationBodyFor(saved: VoipMessage)"
        )
        assertTrue(
            "announceIncomingMessage must guard on the active thread key",
            announce.contains("if (!unsaved && activeMessageThreadKey == saved.threadKey)")
        )
        assertTrue(
            "on-screen branch must mark the thread read",
            announce.contains("voipMessageRepository?.markThreadRead(saved.threadKey)")
        )
        assertBefore(
            announce,
            "voipMessageRepository?.markThreadRead(saved.threadKey)",
            "SipForegroundService.showIncomingMessageNotification(",
            "announceIncomingMessage markRead-before-notification-branch"
        )
        // markThreadRead is in the on-screen (if) branch, not in the else
        // notification branch: the else that carries the notification follows it.
        val markAt = announce.indexOf("voipMessageRepository?.markThreadRead(saved.threadKey)")
        val elseAt = announce.indexOf("} else {", markAt)
        val notifyAt = announce.indexOf("SipForegroundService.showIncomingMessageNotification(")
        assertTrue("announceIncomingMessage: missing else notification branch after markThreadRead", elseAt >= 0)
        assertTrue(
            "notification must live in the else branch after markThreadRead (on-screen never notifies)",
            markAt < elseAt && elseAt < notifyAt
        )
    }
}
