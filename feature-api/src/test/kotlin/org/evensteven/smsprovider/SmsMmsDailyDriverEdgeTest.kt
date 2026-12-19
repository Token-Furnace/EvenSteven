package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression coverage for daily-driver SMS/MMS edge cases flagged by
 * 133-qwen4 (GOAL-P1-tailnet-sms.md Item 2 / #42): short-code recipients,
 * long/multipart SMS with Unicode/emoji (UTF-16 surrogate pairs), group-MMS
 * participant handling, and MMS MIME/size-cap enforcement.
 *
 * These tests pin the existing behavior of the pure model/dispatch slices; they
 * do not add Android adapters, segmentation (GSM-7/UCS-2 splitting is an
 * adapter concern), or persistence.
 */
class SmsMmsDailyDriverEdgeTest {

    // ---- Short-code addresses (5-6 digit bank/2FA/carrier codes) ----

    @Test
    fun shortCodeRecipientIdsAreAcceptedAsOpaqueNonBlankIds() {
        // The pure MMS model treats recipient ids as opaque (no NANP parsing).
        // Short codes must not be rejected by the non-blank invariant.
        val headers = MmsHeaders(
            recipientIds = listOf("55555", "123456", "7726"),
        )
        assertEquals(listOf("55555", "123456", "7726"), headers.recipientIds)
        assertEquals(3, headers.recipientIds.size)
    }

    @Test
    fun inboundDescriptorParserKeepsShortCodeSenderAndRecipients() {
        val result = InboundMmsDescriptorParser.parse(
            headers = mapOf(
                "content-type" to MMS_CONTENT_TYPE,
                "transaction-id" to "txn-short",
                "message-id" to "msg-short",
                "from" to "55555",
                "to" to "123456, 7726",
                "subscription-id" to "1",
            ),
            parts = emptyList(),
        )
        assertTrue(result is InboundMmsParseResult.Parsed)
        val descriptor = (result as InboundMmsParseResult.Parsed).descriptor
        assertEquals("55555", descriptor.senderId)
        assertEquals(listOf("123456", "7726"), descriptor.headers.recipientIds)
    }

    @Test
    fun smsEligibilityIsAboutRoleNotRecipientAddress() {
        // No recipient normalization/validation exists in SmsEligibility; it is a
        // pure role/permission predicate. A READY snapshot stays READY regardless
        // of any destination (short codes are routed by the adapter, not here).
        val ready = smsRoleSnapshotOf(
            roleSupported = true,
            roleAvailable = true,
            roleHeld = true,
            wasHeld = false,
            permissionsGranted = true,
        )
        assertEquals(SmsEligibility.READY, eligibilityOf(ready))
    }

    // ---- Long/multipart SMS with Unicode/emoji (UTF-16 surrogate pairs) ----

    private class RecordingSender(
        override val subscriptionId: Int,
        private val outcomes: MutableList<SmsSendResult> = mutableListOf(),
    ) : OutgoingSmsSender {
        val sent = mutableListOf<OutgoingSmsPart>()
        override fun send(part: OutgoingSmsPart): SmsSendResult {
            sent += part
            return if (outcomes.isEmpty()) SmsSendResult.Sent else outcomes.removeAt(0)
        }
    }

    @Test
    fun longMultipartEmojiMessagePreservesOrderBodiesAndPerPartState() {
        // 6-part message mixing BMP, CJK, and surrogate-pair emoji. The pure
        // dispatch layer stores pre-split bodies opaquely; it must not truncate,
        // reorder, or corrupt UTF-16 content.
        val bodies = listOf(
            "Hello 😀",                       // emoji (surrogate pair)
            "A" + "🙂".repeat(50) + "Z",      // long emoji run
            "CJK 汉字テスト한글",                // CJK/BMP multilingual
            "Math 𝄞 music",                   // SMP symbol (surrogate pair)
            "Flags 🇨🇦 ok",                    // regional-indicator pair
            "End 👨‍👩‍👧‍👦 family",             // ZWJ emoji sequence
        )
        val sender = RecordingSender(1)
        val dispatcher = OutgoingSmsDispatcher(
            SmsSubscriptionResolver { sender },
            SmsEligibilityProvider { SmsEligibility.READY },
        )
        val queued = dispatcher.queueMessage("m-emoji", 1, bodies)
        assertEquals(6, queued.size)
        assertEquals((0..5).toList(), queued.map { it.id.partIndex })
        assertEquals(bodies, queued.map { it.body })

        // Fail the middle part; others must still dispatch independently.
        val scriptedSender = RecordingSender(
            1,
            mutableListOf(
                SmsSendResult.Sent,
                SmsSendResult.Sent,
                SmsSendResult.Failed, // part 2
                SmsSendResult.Sent,
                SmsSendResult.Sent,
                SmsSendResult.Sent,
            ),
        )
        val dispatcher2 = OutgoingSmsDispatcher(
            SmsSubscriptionResolver { scriptedSender },
            SmsEligibilityProvider { SmsEligibility.READY },
        )
        dispatcher2.queueMessage("m-emoji-2", 1, bodies)
        val steps = dispatcher2.dispatchMessage("m-emoji-2")

        assertEquals(6, steps.size)
        assertEquals(
            listOf(
                OutgoingDispatchOutcome.SENT,
                OutgoingDispatchOutcome.SENT,
                OutgoingDispatchOutcome.FAILED,
                OutgoingDispatchOutcome.SENT,
                OutgoingDispatchOutcome.SENT,
                OutgoingDispatchOutcome.SENT,
            ),
            steps.map { it.outcome },
        )
        val parts = dispatcher2.partsOfMessage("m-emoji-2")
        assertEquals(bodies, parts.map { it.body }) // no truncation/corruption
        assertEquals(OutgoingSmsPartState.FAILED, parts[2].state)
        assertTrue(parts[0].state.wasSent)
        assertTrue(parts[5].state.wasSent)
        assertEquals(6, scriptedSender.sent.size)
        assertEquals(bodies, scriptedSender.sent.map { it.body })
    }

    @Test
    fun snapshotCodecRoundTripsEmojiAndLongMultipartBodies() {
        val bodies = listOf(
            "😀",
            "prefix-" + "é".repeat(200) + "-suffix",
            "𝄞𝄢𝄡", // SMP surrogate pairs
            "line1\nline2\tline3",
            "literal dash - body",
        )
        var state = OutgoingSmsState()
        for ((index, body) in bodies.withIndex()) {
            state = OutgoingSmsDispatch.queue(
                state,
                OutgoingSmsPart(
                    id = OutgoingSmsPartId("m-snap", index),
                    subscriptionId = 3,
                    body = body,
                ),
            )
        }
        // Mark first SENT, second SENDING (in-flight), rest QUEUED.
        val sent = OutgoingSmsDispatch.dispatch(
            state,
            OutgoingSmsPartId("m-snap", 0),
            SmsEligibilityProvider { SmsEligibility.READY },
            SmsSubscriptionResolver {
                object : OutgoingSmsSender {
                    override val subscriptionId: Int = 3
                    override fun send(part: OutgoingSmsPart): SmsSendResult =
                        SmsSendResult.Sent
                }
            },
        ).state
        val inFlight = replacePartForTest(
            sent,
            sent.part(OutgoingSmsPartId("m-snap", 1))!!.copy(state = OutgoingSmsPartState.SENDING),
        )

        val encoded = OutgoingSmsSnapshotCodec.encode(inFlight)
        val decoded = OutgoingSmsSnapshotCodec.decode(encoded)
        assertTrue(decoded != null)
        val decodedState = decoded!!

        val restoredParts = decodedState.partsOfMessage("m-snap")
        assertEquals(5, restoredParts.size)
        assertEquals(bodies, restoredParts.map { it.body })
        assertEquals(OutgoingSmsPartState.SENT, restoredParts[0].state)
        // In-flight SENDING normalizes to UNKNOWN (never re-sent).
        assertEquals(OutgoingSmsPartState.UNKNOWN, restoredParts[1].state)
        assertEquals(OutgoingSmsFailure.SENDER_UNCERTAIN, restoredParts[1].failure)
        assertEquals(OutgoingSmsPartState.QUEUED, restoredParts[2].state)
        assertEquals(OutgoingSmsPartState.QUEUED, restoredParts[4].state)
    }

    // ---- Group MMS (>2 participants), dedup/self, ordering stability ----

    @Test
    fun groupMmsThreadKeyDedupesDuplicatesAndSelfAndIsStable() {
        val group = MmsThreadKey.of(
            subscriptionId = 1,
            participants = listOf("+15550001111", "+15550002222", "+15550003333", "+15550002222"),
        )
        assertTrue(group.isGroup)
        assertEquals(3, group.participantCount)
        assertEquals(group, MmsThreadKey.of(1, listOf("+15550003333", "+15550001111", "+15550002222")))
    }

    @Test
    fun inboundGroupMessageDedupesSelfRecipientAndPreservesSenderFirst() {
        val msg = InboundMmsMessage.create(
            senderId = "+15550001111",
            recipientIds = listOf("+15550002222", "+15550001111", "+15550003333", "+15550002222"),
            subscriptionId = 2,
            transactionId = "txn-group",
            messageId = "msg-group",
            parts = listOf(
                SequencedMmsPart(0, MmsPart(MmsPartType.TEXT, "text/plain", 5, text = "hi")),
            ),
        )
        // sender first, then recipients de-duped preserving first-seen order
        assertEquals(
            listOf("+15550001111", "+15550002222", "+15550003333"),
            msg.participants,
        )
        val key = MmsThreadKey.fromMessage(msg)
        assertTrue(key.isGroup)
        assertEquals(3, key.participantCount)
    }

    @Test
    fun groupThreadKeyIsDistinctPerSubscriptionAndFromDirect() {
        val direct = MmsThreadKey.of(1, listOf("+15550001111", "+15550002222"))
        val group = MmsThreadKey.of(1, listOf("+15550001111", "+15550002222", "+15550003333"))
        val groupOtherSub = MmsThreadKey.of(2, listOf("+15550001111", "+15550002222", "+15550003333"))
        assertFalse(direct.isGroup)
        assertTrue(group.isGroup)
        assertTrue(direct.value != group.value)
        assertTrue(group.value != groupOtherSub.value)
        assertTrue(group.value.startsWith("mms:1:"))
        assertTrue(groupOtherSub.value.startsWith("mms:2:"))
    }

    // ---- MMS attachment MIME/size-cap enforcement ----

    @Test
    fun validateMmsEnforcesSizeCapsAndPartCountBoundaries() {
        val limits = MmsLimits(maxMessageBytes = 100, maxPartBytes = 60, maxParts = 2)
        val ok = validateMms(
            listOf(
                MmsPart(MmsPartType.IMAGE, "image/jpeg", 60, location = "content://p/1"),
                MmsPart(MmsPartType.TEXT, "text/plain", 40, text = "hi"),
            ),
            MmsHeaders(listOf("+15550001111")),
            limits,
        )
        assertTrue(ok.isValid)
        assertEquals(100L, ok.totalBytes)

        val tooManyParts = validateMms(
            listOf(
                MmsPart(MmsPartType.TEXT, "text/plain", 1, text = "a"),
                MmsPart(MmsPartType.TEXT, "text/plain", 1, text = "b"),
                MmsPart(MmsPartType.TEXT, "text/plain", 1, text = "c"),
            ),
            MmsHeaders(listOf("+15550001111")),
            limits,
        )
        assertFalse(tooManyParts.isValid)
        assertEquals(MmsFailure.TOO_MANY_PARTS, tooManyParts.primaryFailure)

        val partTooLarge = validateMms(
            listOf(MmsPart(MmsPartType.IMAGE, "image/jpeg", 61, location = "content://p/2")),
            MmsHeaders(listOf("+15550001111")),
            limits,
        )
        assertFalse(partTooLarge.isValid)
        assertEquals(MmsFailure.PART_TOO_LARGE, partTooLarge.primaryFailure)

        val messageTooLarge = validateMms(
            listOf(
                MmsPart(MmsPartType.IMAGE, "image/jpeg", 60, location = "content://p/3"),
                MmsPart(MmsPartType.IMAGE, "image/jpeg", 41, location = "content://p/4"),
            ),
            MmsHeaders(listOf("+15550001111")),
            limits,
        )
        assertFalse(messageTooLarge.isValid)
        assertEquals(MmsFailure.MESSAGE_TOO_LARGE, messageTooLarge.primaryFailure)
    }

    @Test
    fun inboundParserAcceptsMmsContentTypeCaseInsensitively() {
        // RFC 2045: MIME types are case-insensitive. Real carriers/gateways may
        // vary case on the WAP push content-type header.
        val result = InboundMmsDescriptorParser.parse(
            headers = mapOf(
                "content-type" to "application/vnd.wap.mms-message".uppercase(),
                "transaction-id" to "t-case",
                "message-id" to "m-case",
            ),
            parts = emptyList(),
        )
        assertTrue(result is InboundMmsParseResult.Parsed)
        val descriptor = (result as InboundMmsParseResult.Parsed).descriptor
        assertEquals("t-case", descriptor.transactionId)
    }

    @Test
    fun inboundParserRejectsUnsupportedMimeButAcceptsStandardMediaTypes() {
        val base = mapOf(
            "content-type" to MMS_CONTENT_TYPE,
            "transaction-id" to "t1",
            "message-id" to "m1",
        )
        val bad = InboundMmsDescriptorParser.parse(
            base,
            listOf(MmsPart(MmsPartType.APPLICATION, "application/smil", 10, location = "content://p/s")),
        )
        assertEquals(InboundMmsParseResult.UnsupportedPartContent, bad)

        val octet = InboundMmsDescriptorParser.parse(
            base,
            listOf(MmsPart(MmsPartType.APPLICATION, "application/octet-stream", 10, location = "content://p/o")),
        )
        assertEquals(InboundMmsParseResult.UnsupportedPartContent, octet)

        val ok = InboundMmsDescriptorParser.parse(
            base,
            listOf(
                MmsPart(MmsPartType.TEXT, "text/plain", 5, text = "hi"),
                MmsPart(MmsPartType.IMAGE, "image/jpeg", 10, location = "content://p/i"),
                MmsPart(MmsPartType.AUDIO, "audio/amr", 10, location = "content://p/a"),
                MmsPart(MmsPartType.VIDEO, "video/mp4", 10, location = "content://p/v"),
            ),
        )
        assertTrue(ok is InboundMmsParseResult.Parsed)
        val desc = (ok as InboundMmsParseResult.Parsed).descriptor
        assertEquals(4, desc.parts.size)
    }

    @Test
    fun inboundParserRejectsDuplicateLocatorAndInvalidSubscription() {
        val base = mapOf(
            "content-type" to MMS_CONTENT_TYPE,
            "transaction-id" to "t1",
            "message-id" to "m1",
        )
        val dup = InboundMmsDescriptorParser.parse(
            base,
            listOf(
                MmsPart(MmsPartType.IMAGE, "image/jpeg", 10, location = "content://p/same"),
                MmsPart(MmsPartType.IMAGE, "image/png", 10, location = "content://p/same"),
            ),
        )
        assertEquals(InboundMmsParseResult.DuplicatePartLocator, dup)

        val badSub = InboundMmsDescriptorParser.parse(
            base + ("subscription-id" to "-1"),
            emptyList(),
        )
        assertEquals(InboundMmsParseResult.InvalidSubscriptionId, badSub)
    }

    @Test
    fun mmsSizeCapsEnforcedOnTransferController() {
        val fetcher = object : MmsContentFetcher {
            override fun fetch(part: MmsPart): MmsFetchResult =
                MmsFetchResult.Bytes(ByteArray(50))
        }
        val released = mutableListOf<InboundMmsMessage>()
        val controller = MmsTransferController(
            fetcher = fetcher,
            maxPartBytes = 40,
            maxMessageBytes = 100,
            releaseTemp = { released += it },
        )
        val msg = InboundMmsMessage.create(
            senderId = "+15550001111",
            recipientIds = listOf("+15550002222"),
            subscriptionId = 1,
            transactionId = "txn-cap",
            messageId = "msg-cap",
            parts = listOf(SequencedMmsPart(0, MmsPart(MmsPartType.IMAGE, "image/jpeg", 10, location = "content://p/1"))),
        )
        controller.onDelivery(msg)
        val record = controller.download(1, "txn-cap")
        assertEquals(InboundMmsTransferState.FAILED, record?.transferState)
        assertEquals(MmsTransferFailure.PART_TOO_LARGE, record?.failure)
        assertEquals(0L, record?.retainedByteCount)
    }
}

/**
 * Test-only helper to replace a part in a state (mirrors internal replace used
 * by dispatch) so we can model an in-flight SENDING snapshot without touching
 * production code.
 */
private fun replacePartForTest(
    state: OutgoingSmsState,
    part: OutgoingSmsPart,
): OutgoingSmsState {
    val bound = state.partsBySubscription[part.subscriptionId].orEmpty()
    return state.copy(
        partsBySubscription = state.partsBySubscription +
            (part.subscriptionId to (bound + (part.id to part))),
    )
}
