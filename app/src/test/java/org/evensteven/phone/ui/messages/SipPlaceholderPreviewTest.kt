package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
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

    private fun message(
        id: String,
        body: String,
        timestampMs: Long,
        direction: VoipMessageDirection = VoipMessageDirection.INCOMING,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
    ) = VoipMessage(
        id = id,
        threadKey = "acc-1|alice@pbx.local",
        accountId = "acc-1",
        remoteAddress = "alice@pbx.local",
        remoteDisplayName = "Alice",
        body = body,
        direction = direction,
        status = VoipMessageStatus.RECEIVED,
        transport = transport,
        timestampMs = timestampMs,
    )

    @Test
    fun blankPieceInABurstSaysPartWasLost() {
        // #1145 signature 1: readable pieces, then an empty piece in the
        // same burst (the ~640-char cut) — deterministic from neighbours.
        val items = listOf(
            message("m1", "piece one", 1_000L),
            message("m2", "piece two", 6_000L),
            message("m3", "", 8_000L),
        ).toMessageItems()
        assertEquals(listOf(false, false, true), items.map { it.lostPartPlaceholder })
    }

    @Test
    fun standaloneBlankStaysGenericCannotShow() {
        val items = listOf(
            message("m1", "earlier text", 1_000L),
            message("m2", "", 1_000L + LOST_PART_BURST_MS + 1),
        ).toMessageItems()
        assertEquals(listOf(false, false), items.map { it.lostPartPlaceholder })
        assertFalse(listOf(message("only", "", 5_000L)).toMessageItems().single().lostPartPlaceholder)
    }

    @Test
    fun blankAfterOutgoingOrCarrierTextStaysGeneric() {
        val afterOutgoing = listOf(
            message("m1", "mine", 1_000L, direction = VoipMessageDirection.OUTGOING),
            message("m2", "", 2_000L),
        ).toMessageItems()
        assertFalse(afterOutgoing.last().lostPartPlaceholder)
        val afterCarrier = listOf(
            message("m1", "carrier piece", 1_000L, transport = VoipMessageTransport.CARRIER_SMS),
            message("m2", "", 2_000L),
        ).toMessageItems()
        assertFalse(afterCarrier.last().lostPartPlaceholder)
    }
}
