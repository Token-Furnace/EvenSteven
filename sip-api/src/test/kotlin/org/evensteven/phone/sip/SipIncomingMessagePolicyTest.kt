package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun libraryIsAskedToTakePictureAndFileTypes() {
        // A type missing here is answered 415 and the user sees nothing.
        val accepted = SipIncomingMessagePolicy.ACCEPTED_CONTENT_TYPES
        listOf(
            "image/png", "image/jpeg", "video/mp4", "audio/amr", "application/pdf", "text/vcard",
            "application/x-acro-filetransfer+json", "multipart/mixed",
        ).forEach {
            assertTrue(it, it in accepted)
        }
        assertEquals(accepted.size, accepted.distinct().size)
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

    @Test
    fun `picture or file is non-text, an empty text is not`() {
        assertTrue(SipIncomingMessagePolicy.isNonText("image/jpeg"))
        assertTrue(SipIncomingMessagePolicy.isNonText("multipart/mixed", listOf("text/plain", "application/pdf")))
        assertFalse(SipIncomingMessagePolicy.isNonText("text/plain", listOf("text/plain")))
        assertFalse(SipIncomingMessagePolicy.isNonText("multipart/mixed", listOf("/")))
        assertFalse(SipIncomingMessagePolicy.isNonText(null))
    }
}
