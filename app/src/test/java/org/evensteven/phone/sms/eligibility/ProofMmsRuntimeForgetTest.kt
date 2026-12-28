package org.evensteven.phone.sms.eligibility

import org.evensteven.smsprovider.MmsPart
import org.evensteven.smsprovider.MmsPartType
import org.evensteven.smsprovider.SequencedMmsPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1014: a deleted picture message must not live on as an in-memory card. */
class ProofMmsRuntimeForgetTest {

    private fun card(sub: Int, transaction: String) = ProofMmsRuntime.adapter.deliver(
        senderId = "a", recipientIds = listOf("b"), subscriptionId = sub, transactionId = transaction, messageId = "m-$transaction",
        parts = listOf(SequencedMmsPart(0, MmsPart(MmsPartType.TEXT, "text/plain", 1, text = "body"))),
    )

    @Test
    fun onlyTheCardOfTheDeletedMessageGoesAndOpenScreensHearOfIt() {
        card(71, "gone"); card(71, "stays"); card(72, "gone")
        val before = ProofMmsRuntime.versionValue

        assertTrue(ProofMmsRuntime.forgetMessages(setOf(71 to "gone", 71 to "no card")))

        assertNull(ProofMmsRuntime.controller.record(71, "gone"))
        assertNotNull(ProofMmsRuntime.controller.record(71, "stays"))
        assertNotNull("same id on the other SIM", ProofMmsRuntime.controller.record(72, "gone"))
        assertEquals(before + 1, ProofMmsRuntime.versionValue)
        assertTrue("no card is fine", ProofMmsRuntime.forgetMessages(setOf(71 to "gone")))
        assertEquals(before + 1, ProofMmsRuntime.versionValue)
    }
}
