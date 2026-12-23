package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1114 + TEXTING-MATRIX row 6: no silent drops at SIP intake. A text-less
 * message meant for the user becomes a visible placeholder; typing notices
 * and delivery reports stay invisible; readable text passes through.
 */
class SipIncomingMessagePolicyTest {

    @Test
    fun readableTextIsShownEvenWithFileParts() {
        assertEquals(
            SipIncomingMessagePolicy.Kind.TEXT,
            SipIncomingMessagePolicy.classify("hello", "text/plain", listOf("text/plain")),
        )
        assertEquals(
            SipIncomingMessagePolicy.Kind.TEXT,
            SipIncomingMessagePolicy.classify("see attachment", "multipart/mixed", listOf("image/jpeg")),
        )
    }

    @Test
    fun textlessPictureOrFileMessageIsPlaceholderNotDropped() {
        assertEquals(
            SipIncomingMessagePolicy.Kind.UNSUPPORTED_PLACEHOLDER,
            SipIncomingMessagePolicy.classify("", "image/jpeg"),
        )
        assertEquals(
            SipIncomingMessagePolicy.Kind.UNSUPPORTED_PLACEHOLDER,
            SipIncomingMessagePolicy.classify("  ", null, listOf("application/pdf")),
        )
    }

    @Test
    fun emptyPieceOfALongTextIsPlaceholderNotDropped() {
        // One blank SIP MESSAGE among the pieces of a long text: the gap
        // must show in the conversation instead of vanishing silently.
        assertEquals(
            SipIncomingMessagePolicy.Kind.UNSUPPORTED_PLACEHOLDER,
            SipIncomingMessagePolicy.classify("", "text/plain"),
        )
        assertEquals(
            SipIncomingMessagePolicy.Kind.UNSUPPORTED_PLACEHOLDER,
            SipIncomingMessagePolicy.classify("", null),
        )
    }

    @Test
    fun typingNoticeStaysInvisible() {
        assertEquals(
            SipIncomingMessagePolicy.Kind.NOT_FOR_USER,
            SipIncomingMessagePolicy.classify("", "application/im-iscomposing+xml"),
        )
    }

    @Test
    fun deliveryReportStaysInvisible() {
        assertEquals(
            SipIncomingMessagePolicy.Kind.NOT_FOR_USER,
            SipIncomingMessagePolicy.classify("", "message/delivery-status"),
        )
        assertEquals(
            SipIncomingMessagePolicy.Kind.NOT_FOR_USER,
            SipIncomingMessagePolicy.classify("", null, listOf("application/imdn+xml")),
        )
    }

    @Test
    fun readableTextWinsOverChatterContentType() {
        // A non-blank body is user text even if a part looks like a report.
        assertEquals(
            SipIncomingMessagePolicy.Kind.TEXT,
            SipIncomingMessagePolicy.classify("delivered", "message/delivery-status"),
        )
    }

    @Test
    fun describeCarriesTypeAndSizeOnly() {
        val line = SipIncomingMessagePolicy.describe(
            "image/jpeg",
            listOf("image/jpeg"),
            listOf(1200, 40),
        )
        assertEquals("contentType=image/jpeg,image/jpeg parts=2 bytes=1240", line)
    }
}
