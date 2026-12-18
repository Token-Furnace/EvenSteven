package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.smsprovider.OutgoingSmsMessageRollup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarrierMessageStatusMappingTest {

    @Test
    fun everyRollupValueMapsToTheDocumentedStatus() {
        val expected = mapOf(
            OutgoingSmsMessageRollup.COMPLETE to VoipMessageStatus.SENT,
            OutgoingSmsMessageRollup.IN_PROGRESS to VoipMessageStatus.SENDING,
            OutgoingSmsMessageRollup.HAS_UNKNOWN to VoipMessageStatus.UNKNOWN,
            OutgoingSmsMessageRollup.PARTIAL_FAILURE to VoipMessageStatus.UNKNOWN,
            OutgoingSmsMessageRollup.SUBSCRIPTION_LOST to VoipMessageStatus.UNKNOWN,
        )

        // Exhaustive by construction: a new rollup value fails here until
        // its policy is decided and added to the table.
        assertEquals(OutgoingSmsMessageRollup.entries.toSet(), expected.keys)

        for ((rollup, status) in expected) {
            assertEquals("$rollup", status, rollup.toVoipMessageStatus())
        }
    }

    @Test
    fun completeMeansCarrierAcceptedNotDelivered() {
        assertEquals(VoipMessageStatus.SENT, OutgoingSmsMessageRollup.COMPLETE.toVoipMessageStatus())
    }

    @Test
    fun noRollupEverEnablesVerbatimRetry() {
        // FAILED is the only retryable status in the Messages UI; an aggregate
        // can always hide an accepted part, so none may map to it.
        for (rollup in OutgoingSmsMessageRollup.entries) {
            assertNotEquals("$rollup", VoipMessageStatus.FAILED, rollup.toVoipMessageStatus())
        }
    }

    @Test
    fun uncertainRollupsNeverLookSuccessfulOrIncoming() {
        val uncertain = listOf(
            OutgoingSmsMessageRollup.HAS_UNKNOWN,
            OutgoingSmsMessageRollup.PARTIAL_FAILURE,
            OutgoingSmsMessageRollup.SUBSCRIPTION_LOST,
        )
        for (rollup in uncertain) {
            assertEquals("$rollup", VoipMessageStatus.UNKNOWN, rollup.toVoipMessageStatus())
        }
        for (rollup in OutgoingSmsMessageRollup.entries) {
            assertTrue(
                "$rollup maps to an outgoing-only status",
                rollup.toVoipMessageStatus() != VoipMessageStatus.RECEIVED,
            )
        }
    }
}
