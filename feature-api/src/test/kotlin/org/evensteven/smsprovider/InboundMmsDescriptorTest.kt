package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parser tests for the issue #42 inbound-MMS descriptor slice: complete
 * round-trip, missing/invalid required headers, part model validation,
 * duplicate locators, optional flags and the no-leak convention.
 */
class InboundMmsDescriptorTest {

    private fun baseHeaders(
        contentType: String? = MMS_CONTENT_TYPE,
        transactionId: String? = "txn-1",
        messageId: String? = "msg-1",
        deliveryReport: String? = null,
        readReport: String? = null,
        from: String? = null,
        to: String? = null,
        subscriptionId: String? = null,
    ): Map<String, String> {
        val headers = mutableMapOf<String, String>()
        if (contentType != null) headers["content-type"] = contentType
        if (transactionId != null) headers["transaction-id"] = transactionId
        if (messageId != null) headers["message-id"] = messageId
        if (deliveryReport != null) headers["delivery-report"] = deliveryReport
        if (readReport != null) headers["read-report"] = readReport
        if (from != null) headers["from"] = from
        if (to != null) headers["to"] = to
        if (subscriptionId != null) headers["subscription-id"] = subscriptionId
        return headers
    }

    private fun textPart(): MmsPart =
        MmsPart(
            MmsPartType.TEXT,
            "text/plain",
            12,
            name = "body.txt",
            location = "content://mms/part/1",
            text = "secret body",
        )

    private fun imagePart(): MmsPart =
        MmsPart(
            MmsPartType.IMAGE,
            "image/jpeg",
            34,
            name = "photo.jpg",
            location = "content://mms/part/2",
        )

    private fun parsed(result: InboundMmsParseResult): InboundMmsDescriptor {
        assertTrue("expected Parsed but was $result",
            result is InboundMmsParseResult.Parsed)
        return (result as InboundMmsParseResult.Parsed).descriptor
    }

    @Test
    fun completeDescriptorRoundTripsInMixedPartOrder() {
        val parts = listOf(imagePart(), textPart())
        val result = InboundMmsDescriptorParser.parse(
            baseHeaders(deliveryReport = "true", readReport = "TRUE"),
            parts,
        )

        val descriptor = parsed(result)
        assertEquals("txn-1", descriptor.transactionId)
        assertEquals("msg-1", descriptor.messageId)
        assertEquals(emptyList<String>(), descriptor.headers.recipientIds)
        assertTrue(descriptor.headers.deliveryReport)
        assertTrue(descriptor.headers.readReport)
        assertEquals(parts, descriptor.parts)
        assertEquals(parts.map { it.type },
            descriptor.parts.map { it.type })
        assertEquals("msg-1", descriptor.messageId)
    }

    @Test
    fun senderRecipientsAndSubscriptionArePopulatedFromHeaders() {
        val descriptor = parsed(InboundMmsDescriptorParser.parse(
            baseHeaders(
                from = " sender-1 ",
                to = "recipient-1, recipient-2,, recipient-3 ",
                subscriptionId = "7",
            ),
            listOf(textPart()),
        ))

        assertEquals("sender-1", descriptor.senderId)
        assertEquals(
            listOf("recipient-1", "recipient-2", "recipient-3"),
            descriptor.headers.recipientIds,
        )
        assertEquals(7, descriptor.subscriptionId)
    }

    @Test
    fun absentSenderRecipientsAndSubscriptionStayLegacyCompatible() {
        val descriptor = parsed(InboundMmsDescriptorParser.parse(
            baseHeaders(), listOf(textPart())))

        assertNull(descriptor.senderId)
        assertNull(descriptor.subscriptionId)
        assertEquals(emptyList<String>(), descriptor.headers.recipientIds)
    }

    @Test
    fun invalidSubscriptionIdIsACategoryOnlyFailure() {
        assertEquals(
            InboundMmsParseResult.InvalidSubscriptionId,
            InboundMmsDescriptorParser.parse(
                baseHeaders(subscriptionId = "secret-subscription"), emptyList()),
        )
        assertEquals(
            InboundMmsParseResult.InvalidSubscriptionId,
            InboundMmsDescriptorParser.parse(
                baseHeaders(subscriptionId = "-1"), emptyList()),
        )
        val failure = InboundMmsDescriptorParser.parse(
            baseHeaders(subscriptionId = "secret-subscription"), emptyList())
        assertFalse(failure.toString().contains("secret-subscription"))
    }

    @Test
    fun unsupportedPartContentIsRefusedAfterPartValidation() {
        val smil = MmsPart(
            MmsPartType.APPLICATION, "application/smil", 10,
            location = "content://mms/part/smil")
        val html = MmsPart(
            MmsPartType.TEXT, "text/html", 10, text = "secret html")

        assertEquals(
            InboundMmsParseResult.UnsupportedPartContent,
            InboundMmsDescriptorParser.parse(baseHeaders(), listOf(smil)),
        )
        assertEquals(
            InboundMmsParseResult.UnsupportedPartContent,
            InboundMmsDescriptorParser.parse(baseHeaders(), listOf(html)),
        )
    }

    @Test
    fun supportedPartContentTypesAreAccepted() {
        val audio = MmsPart(
            MmsPartType.AUDIO, "audio/mpeg", 10,
            location = "content://mms/part/audio")
        val video = MmsPart(
            MmsPartType.VIDEO, "Video/MP4; codecs=avc1", 10,
            location = "content://mms/part/video")

        val descriptor = parsed(InboundMmsDescriptorParser.parse(
            baseHeaders(), listOf(audio, video)))
        assertEquals(2, descriptor.parts.size)
    }

    @Test
    fun headerNamesAreLookedUpCaseInsensitively() {
        val result = InboundMmsDescriptorParser.parse(
            mapOf(
                "Content-Type" to MMS_CONTENT_TYPE,
                "Transaction-Id" to "txn-2",
                "MESSAGE-ID" to "msg-2",
            ),
            emptyList(),
        )

        val descriptor = parsed(result)
        assertEquals("txn-2", descriptor.transactionId)
        assertEquals("msg-2", descriptor.messageId)
    }

    @Test
    fun reportFlagsDefaultToFalseWhenAbsent() {
        val descriptor = parsed(
            InboundMmsDescriptorParser.parse(baseHeaders(), listOf(textPart())))

        assertFalse(descriptor.headers.deliveryReport)
        assertFalse(descriptor.headers.readReport)
    }

    @Test
    fun reportFlagsParseIndependently() {
        val deliveryOnly = parsed(InboundMmsDescriptorParser.parse(
            baseHeaders(deliveryReport = "true", readReport = "false"),
            emptyList(),
        ))
        assertTrue(deliveryOnly.headers.deliveryReport)
        assertFalse(deliveryOnly.headers.readReport)

        val readOnly = parsed(InboundMmsDescriptorParser.parse(
            baseHeaders(deliveryReport = "false", readReport = "1"),
            emptyList(),
        ))
        assertFalse(readOnly.headers.deliveryReport)
        assertTrue(readOnly.headers.readReport)
    }

    @Test
    fun absentContentTypeIsMissing() {
        assertEquals(
            InboundMmsParseResult.MissingContentType,
            InboundMmsDescriptorParser.parse(baseHeaders(contentType = null), emptyList()),
        )
    }

    @Test
    fun blankContentTypeIsMissing() {
        assertEquals(
            InboundMmsParseResult.MissingContentType,
            InboundMmsDescriptorParser.parse(baseHeaders(contentType = "  "), emptyList()),
        )
    }

    @Test
    fun wrongContentTypeIsUnsupported() {
        assertEquals(
            InboundMmsParseResult.UnsupportedContentType,
            InboundMmsDescriptorParser.parse(
                baseHeaders(contentType = "text/plain"), emptyList()),
        )
        assertEquals(
            InboundMmsParseResult.UnsupportedContentType,
            InboundMmsDescriptorParser.parse(
                baseHeaders(contentType = " application/vnd.wap.mms-message"),
                emptyList(),
            ),
        )
    }

    @Test
    fun absentOrBlankTransactionIdIsMissing() {
        assertEquals(
            InboundMmsParseResult.MissingTransactionId,
            InboundMmsDescriptorParser.parse(
                baseHeaders(transactionId = null), emptyList()),
        )
        assertEquals(
            InboundMmsParseResult.MissingTransactionId,
            InboundMmsDescriptorParser.parse(
                baseHeaders(transactionId = "  "), emptyList()),
        )
    }

    @Test
    fun absentOrBlankMessageIdIsMissing() {
        assertEquals(
            InboundMmsParseResult.MissingMessageId,
            InboundMmsDescriptorParser.parse(
                baseHeaders(messageId = null), emptyList()),
        )
        assertEquals(
            InboundMmsParseResult.MissingMessageId,
            InboundMmsDescriptorParser.parse(
                baseHeaders(messageId = "  "), emptyList()),
        )
    }

    @Test
    fun duplicatePartLocatorIsRefused() {
        val first = MmsPart(
            MmsPartType.IMAGE, "image/jpeg", 10, location = "content://mms/part/9")
        val second = MmsPart(
            MmsPartType.TEXT, "text/plain", 5, location = "content://mms/part/9")

        assertEquals(
            InboundMmsParseResult.DuplicatePartLocator,
            InboundMmsDescriptorParser.parse(
                baseHeaders(), listOf(first, second)),
        )
    }

    @Test
    fun partsWithoutLocatorsAreNotDuplicateLocators() {
        val first = MmsPart(MmsPartType.TEXT, "text/plain", 5, text = "a")
        val second = MmsPart(MmsPartType.TEXT, "text/plain", 6, text = "b")

        val descriptor = parsed(InboundMmsDescriptorParser.parse(
            baseHeaders(), listOf(first, second)))
        assertEquals(listOf(first, second), descriptor.parts)
    }

    @Test
    fun partsWithDistinctLocatorsAreAccepted() {
        val descriptor = parsed(InboundMmsDescriptorParser.parse(
            baseHeaders(), listOf(textPart(), imagePart())))
        assertEquals(2, descriptor.parts.size)
    }

    @Test
    fun blankPartContentTypeIsRejectedByExistingModelValidation() {
        assertThrows(IllegalArgumentException::class.java) {
            MmsPart(MmsPartType.TEXT, "  ", 5, text = "x")
        }
    }

    @Test
    fun blankPartLocationIsRejectedByExistingModelValidation() {
        assertThrows(IllegalArgumentException::class.java) {
            MmsPart(MmsPartType.IMAGE, "image/jpeg", 5, location = "  ")
        }
    }

    @Test
    fun negativePartSizeIsRejectedByExistingModelValidation() {
        assertThrows(IllegalArgumentException::class.java) {
            MmsPart(MmsPartType.IMAGE, "image/jpeg", -1)
        }
    }

    @Test
    fun oversizePartIsRejectedByExistingModelValidation() {
        val limits = MmsLimits(
            maxMessageBytes = 100,
            maxPartBytes = 50,
            maxParts = 2,
        )
        val oversized = MmsPart(MmsPartType.IMAGE, "image/jpeg", 51)
        val headers = MmsHeaders(recipientIds = listOf("recipient-1"))

        val validation = validateMms(listOf(oversized), headers, limits)
        assertEquals(listOf(MmsFailure.PART_TOO_LARGE), validation.failures)
    }

    @Test
    fun nonTextPartWithTextIsRejectedByExistingModelValidation() {
        assertThrows(IllegalArgumentException::class.java) {
            MmsPart(MmsPartType.IMAGE, "image/jpeg", 5, text = "not allowed")
        }
    }

    @Test
    fun failureValuesNeverCarryHeaderValuesOrExceptionText() {
        val wrongType = InboundMmsDescriptorParser.parse(
            baseHeaders(contentType = "secret-content-type"), emptyList())
        assertEquals(InboundMmsParseResult.UnsupportedContentType, wrongType)
        assertFalse(wrongType.toString().contains("secret-content-type"))

        val missingTxn = InboundMmsDescriptorParser.parse(
            baseHeaders(transactionId = "   "), emptyList())
        assertFalse(missingTxn.toString().contains("txn-1"))
    }

    @Test
    fun descriptorToStringHidesSubjectAndPartText() {
        val descriptor = InboundMmsDescriptor(
            transactionId = "txn-9",
            messageId = "msg-9",
            headers = MmsHeaders(
                recipientIds = listOf("recipient-1"),
                subject = "secret subject",
            ),
            parts = listOf(textPart()),
            senderId = "secret-sender",
            subscriptionId = 3,
        )

        val rendered = descriptor.toString()
        assertFalse(rendered.contains("secret subject"))
        assertFalse(rendered.contains("secret body"))
        assertFalse(rendered.contains("secret-sender"))
        assertFalse(rendered.contains("recipient-1"))
        assertFalse(rendered.contains("body.txt"))
        assertFalse(rendered.contains("content://mms/part/1"))
    }
}
