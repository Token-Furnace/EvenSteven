package org.evensteven.phone.messaging

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #747 Messages-list preview wiring pin (counter-join): [VoipMessageRepository]
 * is an Android adapter with no host-JVM harness in this module (repo
 * precedent: [VoipMessageRepositoryUpdateStatusTest]), so the refresh wiring is
 * pinned from the source: the preview derives from the assembled message only
 * for a SIP_SIMPLE conversation whose latest row can be a counter-join piece,
 * every other conversation keeps the stored latest-row body, and the derivation
 * delegates to the receive-notification policy so the list shows what the shade
 * shows (complete set assembled, incomplete set the piece with its counter).
 */
class VoipMessageListPreviewWiringPinTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt")
    ).first { it.exists() }.readText()

    /** The body of one function, bounded by the next top-level member. */
    private fun functionWindow(signature: String, until: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val end = source.indexOf(until, start + signature.length)
        assertTrue("missing $until after $signature", end > start)
        return source.substring(start + signature.length, end)
    }

    @Test
    fun refreshConversationsDerivesPreviewOnlyForCounterJoinCandidates() {
        val window = functionWindow("fun refreshConversations() {", "private fun counterJoinListPreviewOf")
        assertTrue(
            "the preview override must run only for SIP_SIMPLE conversations",
            window.contains("conversation.transport == VoipMessageTransport.SIP_SIMPLE")
        )
        assertTrue(
            "the preview override must run only when the latest row can be a counter-join piece",
            window.contains("counterOf(conversation.lastMessagePreview) != null")
        )
        assertTrue(
            "the derivation must delegate to the stored-row policy",
            window.contains("counterJoinListPreviewOf(")
        )
        assertTrue(
            "every other conversation must keep the stored latest-row body",
            window.contains("fallback = conversation.lastMessagePreview")
        )
        assertTrue(
            "the published list must carry the derived previews",
            window.contains("_conversations.value = previewed")
        )
    }

    @Test
    fun counterJoinListPreviewOfDelegatesToTheNotificationPolicyWithTheJoinWindow() {
        val window = functionWindow(
            "private fun counterJoinListPreviewOf(",
            "fun exportMessagesHistory("
        )
        assertTrue(
            "an unreadable latest row must fall back to the stored body",
            window.contains("?: return fallback")
        )
        assertTrue(
            "only incoming SIP_SIMPLE counter pieces may be replaced",
            window.contains("latest.transport != VoipMessageTransport.SIP_SIMPLE") &&
                window.contains("latest.direction != VoipMessageDirection.INCOMING") &&
                window.contains("counterOf(latest.body) == null")
        )
        assertTrue(
            "the assembled-message rule must be the receive notification policy",
            window.contains("JoinNotificationPolicy.notificationBody(latest, threadRows)")
        )
        assertTrue(
            "the thread rows must come from the same load window as the thread sheet",
            window.contains("getMessagesForThread(threadKey)")
        )
    }
}
