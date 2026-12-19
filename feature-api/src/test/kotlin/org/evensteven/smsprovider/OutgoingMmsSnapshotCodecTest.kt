package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Snapshot codec tests (issue #42): full round-trip incl. UNKNOWN and
 * restored-SENDING mapping, deterministic serialization, and fail-closed
 * decode — mirroring [OutgoingSmsSnapshotCodecTest] (issue #41).
 */
class OutgoingMmsSnapshotCodecTest {

    private fun part(
        type: MmsPartType = MmsPartType.TEXT,
        contentType: String = "text/plain",
        sizeBytes: Long = 10,
        name: String? = null,
        location: String? = null,
        text: String? = null,
    ): MmsPart = MmsPart(type, contentType, sizeBytes, name, location, text)

    private fun headers(
        recipientIds: List<String> = listOf("recipient-1"),
        subject: String? = "subject",
        expiryMillis: Long? = 1_000,
        deliveryReport: Boolean = false,
        readReport: Boolean = false,
    ): MmsHeaders = MmsHeaders(
        recipientIds = recipientIds,
        subject = subject,
        expiryMillis = expiryMillis,
        deliveryReport = deliveryReport,
        readReport = readReport,
    )

    private fun message(
        id: String = "m1",
        subscriptionId: Int = 1,
        headers: MmsHeaders = headers(),
        parts: List<MmsPart> = listOf(part()),
        state: OutgoingMmsMessageState = OutgoingMmsMessageState.QUEUED,
        failure: MmsFailure? = null,
        reports: MmsReports = MmsReports(),
    ): OutgoingMmsMessage = OutgoingMmsMessage(
        OutgoingMmsMessageId(id), subscriptionId, headers, parts, state, failure, reports)

    private fun stateOf(vararg messages: OutgoingMmsMessage): OutgoingMmsState =
        OutgoingMmsState(messages.groupBy { it.subscriptionId }
            .mapValues { (_, bound) -> bound.associateBy { it.id } })

    @Test
    fun roundTripPreservesEveryStateFailureReportAndPart() {
        val original = stateOf(
            message(
                id = "m1",
                headers = headers(
                    recipientIds = listOf("recipient-1"),
                    subject = "hello",
                    expiryMillis = 86_400_000,
                    deliveryReport = true,
                    readReport = true,
                ),
                parts = listOf(
                    part(MmsPartType.TEXT, "text/plain", 12, "note.txt", "/tmp/note.txt", "hello world"),
                    part(MmsPartType.IMAGE, "image/jpeg", 0, "photo.jpg", "content://photo/1", null),
                ),
                state = OutgoingMmsMessageState.SENT,
                reports = MmsReports(delivered = true, read = true),
            ),
            message(
                id = "m2",
                subscriptionId = 7,
                headers = headers(recipientIds = listOf("r-a", "r-b", "r-c"), subject = null, expiryMillis = null),
                parts = listOf(
                    part(MmsPartType.AUDIO, "audio/amr", 5_000, "voice.amr", null, null),
                    part(MmsPartType.VIDEO, "video/mp4", 1_234_567_890, "clip.mp4", null, null),
                    part(MmsPartType.APPLICATION, "application/pdf", 999, "doc.pdf", null, null),
                ),
                state = OutgoingMmsMessageState.FAILED,
                failure = MmsFailure.SEND_FAILED,
            ),
            message(
                id = "m3",
                state = OutgoingMmsMessageState.UNKNOWN,
                failure = MmsFailure.SENDER_UNCERTAIN,
            ),
            message(
                id = "m4",
                state = OutgoingMmsMessageState.SUBSCRIPTION_LOST,
                failure = MmsFailure.SUBSCRIPTION_CHANGED,
            ),
        )

        val decoded = OutgoingMmsSnapshotCodec.decode(
            OutgoingMmsSnapshotCodec.encode(original))

        assertEquals(original, decoded)
        val m1 = checkNotNull(checkNotNull(decoded).message(OutgoingMmsMessageId("m1")))
        assertEquals("hello world", m1.parts.first { it.type == MmsPartType.TEXT }.text ?: "")
        assertEquals(OutgoingMmsMessageState.SENT, m1.state)
        assertTrue(m1.reports.delivered && m1.reports.read)
        assertEquals(86_400_000L, m1.headers.expiryMillis)
    }

    @Test
    fun roundTripGroupRecipientsMultipleAttachmentsAndUnicode() {
        val original = stateOf(
            message(
                id = "g1",
                headers = headers(
                    recipientIds = listOf("alice", "bob", "carol"), // a group per MmsThreadKey.isGroup
                    subject = "Lunch ✓ 🍣 — ünïcodé",
                ),
                parts = listOf(
                    part(MmsPartType.TEXT, "text/plain", 3, "🍱-note.txt", null, "yay 🍱"),
                    part(MmsPartType.IMAGE, "image/png", 4_096, "screenshot.png", "content://screenshot/2", null),
                    part(MmsPartType.AUDIO, "audio/ogg", 0, null, null, null),
                ),
            ),
        )

        val decoded = OutgoingMmsSnapshotCodec.decode(
            OutgoingMmsSnapshotCodec.encode(original))

        assertEquals(original, decoded)
        val g1 = checkNotNull(checkNotNull(decoded).message(OutgoingMmsMessageId("g1")))
        assertEquals(listOf("alice", "bob", "carol"), g1.headers.recipientIds)
        assertEquals("Lunch ✓ 🍣 — ünïcodé", g1.headers.subject)
        assertEquals("yay 🍱", g1.parts.first { it.type == MmsPartType.TEXT }.text)
    }

    @Test
    fun roundTripEmptyOptionalFields() {
        val original = stateOf(
            message(
                id = "e1",
                headers = headers(recipientIds = listOf("r-1"), subject = null, expiryMillis = null),
                parts = listOf(
                    part(MmsPartType.TEXT, "text/plain", 0, text = ""),
                    part(MmsPartType.IMAGE, "image/gif", 7),
                ),
                reports = MmsReports(),
            ),
        )

        val decoded = OutgoingMmsSnapshotCodec.decode(
            OutgoingMmsSnapshotCodec.encode(original))

        assertEquals(original, decoded)
        val e1 = checkNotNull(checkNotNull(decoded).message(OutgoingMmsMessageId("e1")))
        assertNull(e1.headers.subject)
        assertNull(e1.headers.expiryMillis)
        assertFalse(e1.reports.delivered || e1.reports.read)
        assertEquals(2, e1.parts.size)
        assertNull(e1.parts.first().name)
        assertNull(e1.parts.first().location)
        assertEquals("", e1.parts.first().text)
    }

    @Test
    fun emptyStateRoundTrips() {
        val encoded = OutgoingMmsSnapshotCodec.encode(OutgoingMmsState())
        assertEquals("EMMS1\n0", encoded)
        assertEquals(OutgoingMmsState(), OutgoingMmsSnapshotCodec.decode(encoded))
    }

    @Test
    fun restoredSendingDecodesToUnknownAndIsNeverResent() {
        val sending = message(id = "m1", state = OutgoingMmsMessageState.SENDING)
        val encoded = OutgoingMmsSnapshotCodec.encode(stateOf(sending))

        val decoded = checkNotNull(OutgoingMmsSnapshotCodec.decode(encoded))
        val restored = decoded.message(OutgoingMmsMessageId("m1"))

        assertEquals(OutgoingMmsMessageState.UNKNOWN, restored?.state)
        assertEquals(MmsFailure.SENDER_UNCERTAIN, restored?.failure)

        // Seeding a dispatcher with the decoded state excludes redispatch.
        val sender = FakeMmsSender(1)
        val resolver = FakeMmsResolver().apply { senders[1] = sender }
        val dispatcher = OutgoingMmsDispatcher(
            resolver,
            SmsEligibilityProvider { SmsEligibility.READY },
            MmsLimits(maxMessageBytes = 1_000_000, maxPartBytes = 1_000_000, maxParts = 100),
            decoded,
        )
        assertEquals(
            OutgoingMmsDispatchOutcome.ALREADY_DISPATCHED,
            dispatcher.dispatch(OutgoingMmsMessageId("m1")).outcome,
        )
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun deterministicEncodingIndependentOfInsertionOrder() {
        val first = stateOf(message(id = "b", subscriptionId = 2), message(id = "a", subscriptionId = 1))
        val second = stateOf(message(id = "a", subscriptionId = 1), message(id = "b", subscriptionId = 2))

        assertEquals(
            OutgoingMmsSnapshotCodec.encode(first),
            OutgoingMmsSnapshotCodec.encode(second),
        )
        // Deterministic across repeated encodes.
        assertEquals(
            OutgoingMmsSnapshotCodec.encode(first),
            OutgoingMmsSnapshotCodec.encode(first),
        )
    }

    @Test
    fun largeAndBoundaryValuesRoundTrip() {
        val original = stateOf(
            message(
                id = "m1",
                subscriptionId = 0,
                headers = headers(
                    recipientIds = List(50) { "recipient-$it" },
                    subject = "x".repeat(10_000),
                ),
                parts = List(40) { part(MmsPartType.IMAGE, "image/webp", Long.MAX_VALUE) },
            ),
            message(id = "m2", subscriptionId = Int.MAX_VALUE, parts = listOf(part(sizeBytes = 0))),
        )

        val decoded = OutgoingMmsSnapshotCodec.decode(
            OutgoingMmsSnapshotCodec.encode(original))

        assertEquals(original, decoded)
    }

    @Test
    fun corruptInputFailsClosed() {
        val valid = OutgoingMmsSnapshotCodec.encode(stateOf(
            message(
                id = "m1",
                headers = headers(recipientIds = listOf("recipient-1"), subject = "subject", expiryMillis = null),
                parts = listOf(part()),
            ),
        ))
        val corrupt = listOf(
            null,
            "",
            "EMMS1",
            "WRONG1\n0",
            "EMMS1\nx",
            "EMMS1\n-1",
            "EMMS1\n1", // promised message line missing
            "$valid\nextra", // trailing data
            "$valid\n", // trailing newline
            valid.replace("QUEUED", "BOGUS"), // unknown state
            valid.replace(" - ", " NOPE "), // unknown failure category
            valid.replace(" 0 0 ", " 9 0 "), // bad boolean flag
            valid.replace(" -1 ", " 0 "), // expiry must be positive when set
            // Malformed base64 in the message id field.
            valid.replace("bTE=", "!!!not-base64!!!"),
            // Duplicate message id across two lines.
            "EMMS1\n2\n$messageLine\n$messageLine",
            // Negative subscription id.
            valid.replaceFirst("\n1 bTE=", "\n-1 bTE="),
            // Negative part size.
            "EMMS1\n1\n1 bTVtMQ== QUEUED - 0 0 -1 - 1 cmVjaXBpZW50LTE= 1 IMAGE aW1hZ2UvanBlZw== -5 - - -",
            // Text on a non-text part.
            "EMMS1\n1\n1 bTVtMQ== QUEUED - 0 0 -1 - 1 cmVjaXBpZW50LTE= 1 IMAGE aW1hZ2UvanBlZw== 10 - - dGV4dA==",
            // Wrong field count (truncated line: name/location/text missing).
            "EMMS1\n1\n1 bTE= QUEUED - 0 0 -1 - 1 cmVjaXBpZW50LTE= 1 TEXT dGV4dC9wbGFpbg== 10",
        )

        for (input in corrupt) {
            assertNull("expected null for: $input",
                OutgoingMmsSnapshotCodec.decode(input))
        }
    }

    private val messageLine: String by lazy {
        OutgoingMmsSnapshotCodec.encode(stateOf(message(id = "m1")))
            .lines()
            .last()
    }

    private class FakeMmsSender(
        override val subscriptionId: Int,
    ) : OutgoingMmsSender {
        val sent = mutableListOf<OutgoingMmsMessage>()

        override fun send(message: OutgoingMmsMessage): MmsSendResult = MmsSendResult.Sent
    }

    private class FakeMmsResolver : MmsSubscriptionResolver {
        val senders = linkedMapOf<Int, OutgoingMmsSender>()

        override fun resolve(subscriptionId: Int): OutgoingMmsSender? =
            senders[subscriptionId]
    }
}
