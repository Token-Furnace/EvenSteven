package org.evensteven.phone.sms

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.smsprovider.FakeMmsContentFetcher
import org.evensteven.smsprovider.FakeMmsProviderAdapter
import org.evensteven.smsprovider.MmsFetchResult
import org.evensteven.smsprovider.MmsPart
import org.evensteven.smsprovider.MmsPartType
import org.evensteven.smsprovider.MmsThreadRegistry
import org.evensteven.smsprovider.MmsTransferController
import org.evensteven.smsprovider.SequencedMmsPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Stub-conversation builder for registry MMS threads: a group thread (3
 * participants) and a direct thread (2) sharing one participant must stay
 * distinct keys with the proof-slice display fields.
 */
class ProofCarrierSmsHistorySupportStubTest {

    private fun registryWith(
        deliveries: List<Pair<String, List<String>>>,
    ): MmsThreadRegistry {
        val controller = MmsTransferController(
            fetcher = FakeMmsContentFetcher(fallback = MmsFetchResult.Failed),
            maxPartBytes = 1024,
            maxMessageBytes = 4096,
        )
        val adapter = FakeMmsProviderAdapter(controller)
        deliveries.forEachIndexed { index, (sender, recipients) ->
            adapter.deliver(
                senderId = sender,
                recipientIds = recipients,
                subscriptionId = 7,
                transactionId = "txn-$index",
                messageId = "msg-$index",
                parts = listOf(
                    SequencedMmsPart(
                        0,
                        MmsPart(MmsPartType.TEXT, "text/plain", 1, text = "body"),
                    ),
                ),
            )
        }
        return MmsThreadRegistry(controller)
    }

    @Test
    fun groupAndDirectThreadSharingParticipantStayDistinctKeys() {
        val registry = registryWith(
            listOf(
                "g1" to listOf("g2", "g3"),
                "d1" to listOf("g1"),
            ),
        )
        val threads = registry.threads()
        assertEquals(2, threads.size)

        val stubs = ProofCarrierSmsHistorySupport().mmsStubConversations(threads)
        assertEquals(2, stubs.size)

        val group = stubs.single { it.remoteDisplayName == "g1, g2, g3" }
        val direct = stubs.single { it.remoteDisplayName == "d1, g1" }
        assertNotEquals(group.threadKey, direct.threadKey)

        val byKey = stubs.associateBy { it.threadKey }
        assertEquals(threads.map { it.key.value }.toSet(), byKey.keys)
    }

    @Test
    fun stubCarriesProofSliceDisplayFields() {
        val registry = registryWith(listOf("a1" to listOf("a2")))
        val stubs = ProofCarrierSmsHistorySupport()
            .mmsStubConversations(registry.threads())

        assertEquals(1, stubs.size)
        val stub: VoipConversation = stubs.single()
        assertEquals(registry.threads().single().key.value, stub.threadKey)
        assertEquals("carrier:7", stub.accountId)
        assertEquals(VoipMessageTransport.CARRIER_SMS, stub.transport)
        assertEquals("a1", stub.remoteAddress)
        assertEquals("a1, a2", stub.remoteDisplayName)
        assertEquals("", stub.lastMessagePreview)
        assertEquals(0L, stub.lastTimestampMs)
        assertEquals(0, stub.unreadCount)
    }

    @Test
    fun twoMessagesOfOneThreadShareOneStubConversation() {
        val registry = registryWith(
            listOf(
                "b1" to listOf("b2"),
                "b1" to listOf("b2"),
            ),
        )
        // Same participants -> same thread key (distinct transaction ids are
        // later messages of the same thread), so one stub conversation.
        val threads = registry.threads()
        assertEquals(1, threads.size)
        assertEquals(2, threads.single().messages.size)

        val stubs = ProofCarrierSmsHistorySupport()
            .mmsStubConversations(threads)
        assertEquals(1, stubs.size)
        assertEquals(
            threads.single().messages.first().message.senderId,
            stubs.single().remoteAddress,
        )
    }

    @Test
    fun threadWithNoRecordsBuildsNoStub() {
        // An empty summary cannot occur from the registry, but the builder
        // must stay null-safe.
        val empty = org.evensteven.smsprovider.MmsThreadSummary(
            org.evensteven.smsprovider.MmsThreadKey.of(7, listOf("x")),
            emptyList(),
        )
        val stubs = ProofCarrierSmsHistorySupport().mmsStubConversations(listOf(empty))
        assertEquals(0, stubs.size)
    }
}
