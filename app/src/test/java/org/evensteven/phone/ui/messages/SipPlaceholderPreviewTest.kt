package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1114: a blank preview means different things by transport. On a plain
 * SIP thread it is a text-less arrival stored as a placeholder row (the
 * list must say a message arrived that cannot be shown); on carrier and
 * provider threads a blank preview is a picture message.
 */
class SipPlaceholderPreviewTest {

    private fun conversation(
        preview: String,
        transport: VoipMessageTransport,
    ) = VoipConversation(
        threadKey = "acc-1|alice@pbx.local",
        accountId = "acc-1",
        remoteAddress = "alice@pbx.local",
        remoteDisplayName = "Alice",
        lastMessagePreview = preview,
        lastTimestampMs = 1_000L,
        unreadCount = 1,
        transport = transport,
    )

    private fun item(preview: String, transport: VoipMessageTransport) =
        listOf(conversation(preview, transport)).toThreadListItems(emptyList(), emptyMap()).single()

    @Test
    fun blankSipPreviewIsCannotShowPlaceholder() {
        assertTrue(item("", VoipMessageTransport.SIP_SIMPLE).previewIsCannotShow)
    }

    @Test
    fun blankCarrierOrProviderPreviewStaysPictureMessage() {
        assertFalse(item("", VoipMessageTransport.CARRIER_SMS).previewIsCannotShow)
        assertFalse(item("", VoipMessageTransport.VOIP_SMS_GATEWAY).previewIsCannotShow)
    }

    @Test
    fun sipPreviewWithTextIsNotPlaceholder() {
        assertFalse(item("hello", VoipMessageTransport.SIP_SIMPLE).previewIsCannotShow)
    }
}
