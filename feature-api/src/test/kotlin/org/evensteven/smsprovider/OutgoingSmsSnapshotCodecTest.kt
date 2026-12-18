package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Snapshot codec tests (issue #41): full round-trip incl. UNKNOWN and
 * partial messages, restored-SENDING mapping, and fail-closed decode.
 */
class OutgoingSmsSnapshotCodecTest {

    private fun part(
        messageId: String,
        partIndex: Int,
        subscriptionId: Int = 1,
        body: String = "body-$partIndex",
        state: OutgoingSmsPartState = OutgoingSmsPartState.QUEUED,
        failure: OutgoingSmsFailure? = null,
        lateReconciled: Boolean = false,
    ) = OutgoingSmsPart(
        OutgoingSmsPartId(messageId, partIndex), subscriptionId, body, state, failure,
        lateReconciled)

    private fun stateOf(vararg parts: OutgoingSmsPart): OutgoingSmsState =
        OutgoingSmsState(parts.groupBy { it.subscriptionId }
            .mapValues { (_, bound) -> bound.associateBy { it.id } })

    @Test
    fun roundTripPreservesEveryStateFailureAndBody() {
        val original = stateOf(
            part("m1", 0, body = "plain"),
            part("m1", 1, state = OutgoingSmsPartState.SENT),
            part("m1", 2, state = OutgoingSmsPartState.DELIVERED),
            part("m2", 0, state = OutgoingSmsPartState.FAILED,
                failure = OutgoingSmsFailure.SEND_FAILED),
            part("m2", 1, state = OutgoingSmsPartState.UNKNOWN,
                failure = OutgoingSmsFailure.SENDER_UNCERTAIN),
            part("m3", 0, state = OutgoingSmsPartState.SUBSCRIPTION_LOST,
                failure = OutgoingSmsFailure.SUBSCRIPTION_CHANGED),
            part("m4", 0, subscriptionId = 7, body = "",
                state = OutgoingSmsPartState.FAILED,
                failure = OutgoingSmsFailure.SENDER_ERROR),
        )

        val decoded = OutgoingSmsSnapshotCodec.decode(
            OutgoingSmsSnapshotCodec.encode(original))

        assertEquals(original, decoded)
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN,
            checkNotNull(decoded).messageRollup("m2"))
    }

    @Test
    fun roundTripSurvivesDelimitersNewlinesAndUnicode() {
        val trickyBody = "a b\nESMS1 3 SENT - -\nünïcodé ✓ | pipe %25"
        val original = stateOf(
            part("m|1\nx", 0, body = trickyBody),
            part("m|1\nx", 1, body = "second\tpart"),
        )

        val decoded = OutgoingSmsSnapshotCodec.decode(
            OutgoingSmsSnapshotCodec.encode(original))

        assertEquals(original, decoded)
        assertEquals(trickyBody, checkNotNull(decoded).part(
            OutgoingSmsPartId("m|1\nx", 0))?.body)
    }

    @Test
    fun emptyStateRoundTrips() {
        val encoded = OutgoingSmsSnapshotCodec.encode(OutgoingSmsState())
        assertEquals(OutgoingSmsState(), OutgoingSmsSnapshotCodec.decode(encoded))
    }

    @Test
    fun restoredSendingDecodesToUnknownAndIsNeverResent() {
        val sending = part("m1", 0, state = OutgoingSmsPartState.SENDING)
        val encoded = OutgoingSmsSnapshotCodec.encode(stateOf(sending))

        val decoded = checkNotNull(OutgoingSmsSnapshotCodec.decode(encoded))
        val restored = decoded.part(OutgoingSmsPartId("m1", 0))

        assertEquals(OutgoingSmsPartState.UNKNOWN, restored?.state)
        assertEquals(OutgoingSmsFailure.SENDER_UNCERTAIN, restored?.failure)
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN, decoded.messageRollup("m1"))

        // Seeding a dispatcher with the decoded state excludes redispatch.
        val sender = RecordingSender(1)
        val dispatcher = OutgoingSmsDispatcher(
            SmsSubscriptionResolver { sender },
            SmsEligibilityProvider { SmsEligibility.READY },
            decoded,
        )
        assertEquals(
            OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            dispatcher.dispatch(OutgoingSmsPartId("m1", 0)).outcome,
        )
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun lateReconciledFlagRoundTrips() {
        val original = stateOf(
            part("m1", 0, state = OutgoingSmsPartState.SENT, lateReconciled = true),
            part("m1", 1, state = OutgoingSmsPartState.DELIVERED, lateReconciled = true),
            part("m1", 2, state = OutgoingSmsPartState.SENT),
        )

        val decoded = OutgoingSmsSnapshotCodec.decode(
            OutgoingSmsSnapshotCodec.encode(original))

        assertEquals(original, decoded)
    }

    @Test
    fun legacyV1SnapshotDecodesWithLateFlagFalse() {
        // Pre-gate v1 line: 1 0 SENT - bTE= ("m1") YQ== ("a"), no late field.
        val decoded = OutgoingSmsSnapshotCodec.decode("ESMS1\n1\n1 0 SENT - bTE= YQ==")

        val part = checkNotNull(decoded).part(OutgoingSmsPartId("m1", 0))
        assertEquals(OutgoingSmsPartState.SENT, part?.state)
        assertEquals(false, part?.lateReconciled)
        assertEquals("a", part?.body)
    }

    @Test
    fun badLateFlagFailsClosed() {
        val valid = OutgoingSmsSnapshotCodec.encode(
            stateOf(part("m1", 0, state = OutgoingSmsPartState.SENT)))
        assertNull(OutgoingSmsSnapshotCodec.decode(
            valid.replace(Regex(" 0$"), " 2")))
        // A v2 part line missing the late field is also corrupt.
        assertNull(OutgoingSmsSnapshotCodec.decode("ESMS2\n1\n1 0 SENT - bTE= YQ=="))
    }

    @Test
    fun corruptInputFailsClosed() {
        val valid = OutgoingSmsSnapshotCodec.encode(
            stateOf(part("m1", 0, state = OutgoingSmsPartState.SENT)))
        val corrupt = listOf(
            null,
            "",
            "ESMS1",
            "WRONG1\n0",
            "ESMS1\nx",
            "ESMS1\n-1",
            "ESMS1\n1", // promised partmissing
            "ESMS1\n0\nextra", // trailing data
            valid.replace("SENT", "BOGUS"), // unknown state
            valid.replace("SENT", "FAILED") + "\n", // trailing newline data
            // Unknown failure category.
            valid.replace(" - ", " NOPE "),
            // Malformed base64 in message id (last field group).
            "ESMS1\n1\n1 0 SENT - !!!notbase64!!! YQ==",
            // Duplicate part id under two subscriptions.
            "ESMS1\n2\n1 0 SENT - bTE= YQ==\n2 0 SENT - bTE= YQ==",
            // Negative subscription id.
            "ESMS1\n1\n-1 0 SENT - bTE= YQ==",
        )

        for (input in corrupt) {
            assertNull("expected null for: $input",
                OutgoingSmsSnapshotCodec.decode(input))
        }
    }

    private class RecordingSender(
        override val subscriptionId: Int,
    ) : OutgoingSmsSender {
        val sent = mutableListOf<OutgoingSmsPart>()

        override fun send(part: OutgoingSmsPart): SmsSendResult {
            sent += part
            return SmsSendResult.Sent
        }
    }
}
