package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.ProviderSendAttempts
import org.evensteven.phone.messaging.VoipMsDirectPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #757 item 1: the provider's exact words of a refused text are copyable
 * verbatim. [providerWordsOrNull] answers with the words byte for byte as
 * they show under the bubble, and null everywhere a copy action would be
 * wrong: EvenSteven's own sentences, fixed categories, a wordless refusal,
 * or any row that is not a refused text.
 */
class ProviderWordsCopyTest {

    private fun item(
        status: MessageStatusKind,
        errorDetail: String,
        outgoing: Boolean = true
    ) = MessageItemUi(
        stableKey = "k",
        id = "m1",
        accountId = "acc",
        remoteAddress = "2265550199",
        body = "hello",
        isOutgoing = outgoing,
        status = status,
        errorDetail = errorDetail,
        timestampMs = 0L
    )

    @Test
    fun verbatimNonstandardProviderWordsAreReturnedByteForByte() {
        val words = "voip.ms: «quoted» — 3×❌ refused\nline two\ttab 日本語"
        assertEquals(words, providerWordsOrNull(item(MessageStatusKind.REJECTED, words)))
    }

    @Test
    fun verbatimWordsKeepTrailingAndLeadingBytes() {
        val words = "  refused with spaces  "
        assertEquals(words, providerWordsOrNull(item(MessageStatusKind.REJECTED, words)))
    }

    @Test
    fun sipRefusalWordsAreProviderWords() {
        assertEquals("SIP 488 Not Acceptable Here", providerWordsOrNull(item(MessageStatusKind.REJECTED, "SIP 488 Not Acceptable Here")))
        assertEquals("404 Not Found", providerWordsOrNull(item(MessageStatusKind.REJECTED, "404 Not Found")))
    }

    @Test
    fun emptyDetailGivesNoCopyAction() {
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, "")))
    }

    @Test
    fun blankDetailGivesNoCopyAction() {
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, "   ")))
    }

    @Test
    fun wordlessSentinelIsNotProviderWords() {
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, VoipMsDirectPort.REFUSED_NO_REASON)))
    }

    @Test
    fun recipientGuardCategoriesAreNotProviderWords() {
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, VoipMsDirectPort.AMBIGUOUS_COUNTRY)))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, VoipMsDirectPort.UNASSIGNED_AREA)))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, VoipMsDirectPort.NO_LINE_COUNTRY)))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, VoipMsDirectPort.FOREIGN_NATIONAL_SHAPE)))
    }

    @Test
    fun localRefusalSentencesAreNotProviderWords() {
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, "This is not a full US or Canadian phone number. Nothing was sent.")))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, "This line's sending token or DID number is missing or invalid.")))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, "Over 160 characters without pictures needs this line's message server, and none is paired on this line.")))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, "This text is too long to send with a picture. Nothing was sent.")))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, "Too many pictures, or one is too large or of a type that cannot be sent. Nothing was sent.")))
    }

    @Test
    fun fixedCategoryCodesAreNotProviderWords() {
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, ProviderSendAttempts.SEND_ERROR)))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, ProviderSendAttempts.RELAY_REFUSED)))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, ProviderSendAttempts.RELAY_AUTH_REFUSED)))
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, ProviderSendAttempts.PICTURE_NOT_READY)))
    }

    @Test
    fun failedAndUnknownRowsGiveNoCopyAction() {
        assertNull(providerWordsOrNull(item(MessageStatusKind.FAILED, "SIP 488 Not Acceptable Here")))
        assertNull(providerWordsOrNull(item(MessageStatusKind.UNKNOWN, "carrier partial failure")))
        assertNull(providerWordsOrNull(item(MessageStatusKind.SENT, "SIP 488 Not Acceptable Here")))
    }

    @Test
    fun incomingRefusedTextGivesNoCopyAction() {
        assertNull(providerWordsOrNull(item(MessageStatusKind.REJECTED, "SIP 488 Not Acceptable Here", outgoing = false)))
    }

    @Test
    fun providerPhraseIsNotAnEvenStevenSentence() {
        assertFalse(VoipMsDirectPort.isEvenStevenSentence("SIP 488 Not Acceptable Here"))
        assertTrue(VoipMsDirectPort.isEvenStevenSentence(VoipMsDirectPort.REFUSED_NO_REASON))
        assertTrue(VoipMsDirectPort.isEvenStevenSentence(VoipMsDirectPort.AMBIGUOUS_COUNTRY))
    }
}