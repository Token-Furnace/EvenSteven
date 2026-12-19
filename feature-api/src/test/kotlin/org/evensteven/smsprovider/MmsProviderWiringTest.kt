package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the issue #42 provider wiring layer: fake-provider
 * delivery (descriptor and direct), thread grouping (group vs direct
 * sharing a participant, same participants across transactions,
 * subscription scoping), display-state/action mapping, and the
 * no-leak conventions. All against the fake fetcher — no carrier,
 * no permissions, no device.
 */
class MmsProviderWiringTest {

    private fun textPart(
        size: Long = 5,
        text: String = "secret body",
        location: String = "content://mms/secret-text",
    ): MmsPart = MmsPart(
        MmsPartType.TEXT,
        "text/plain",
        size,
        name = "secret-note.txt",
        location = location,
        text = text,
    )

    private fun imagePart(
        size: Long = 6,
        location: String = "content://mms/secret-photo",
    ): MmsPart = MmsPart(
        MmsPartType.IMAGE,
        "image/jpeg",
        size,
        name = "secret-photo.jpg",
        location = location,
    )

    private fun descriptor(
        senderId: String? = "alice-secret",
        subscriptionId: Int? = 1,
        transactionId: String = "txn-1",
        messageId: String = "msg-1",
        recipients: List<String> = listOf("bob-secret", "carol-secret"),
        parts: List<MmsPart> = listOf(textPart(), imagePart()),
    ): InboundMmsDescriptor = InboundMmsDescriptor(
        transactionId = transactionId,
        messageId = messageId,
        headers = MmsHeaders(recipientIds = recipients),
        parts = parts,
        senderId = senderId,
        subscriptionId = subscriptionId,
    )

    private fun parts(seq0: MmsPart = textPart(), seq1: MmsPart = imagePart()) =
        listOf(SequencedMmsPart(0, seq0), SequencedMmsPart(1, seq1))

    private fun rig(
        fetcher: FakeMmsContentFetcher = FakeMmsContentFetcher(
            fallback = MmsFetchResult.Bytes(byteArrayOf(1, 2, 3)),
        ),
    ): Triple<MmsTransferController, FakeMmsProviderAdapter, MmsThreadRegistry> {
        val controller = MmsTransferController(
            fetcher = fetcher,
            maxPartBytes = 1_000,
            maxMessageBytes = 10_000,
        )
        return Triple(
            controller,
            FakeMmsProviderAdapter(controller),
            MmsThreadRegistry(controller),
        )
    }

    // ------------------------------------------------------------ adapter

    @Test
    fun descriptorDeliveryRegistersPendingRecord() {
        val (_, adapter, registry) = rig()

        val record = adapter.onDescriptor(descriptor())

        assertEquals(InboundMmsTransferState.PENDING_DOWNLOAD, record?.transferState)
        assertEquals(
            listOf("alice-secret", "bob-secret", "carol-secret"),
            record?.message?.participants,
        )
        assertEquals(1, registry.threads().size)
    }

    @Test
    fun legacyDescriptorWithoutSenderRegistersNothing() {
        val (_, adapter, registry) = rig()

        val record = adapter.onDescriptor(descriptor(senderId = null))

        assertNull(record)
        assertTrue(registry.threads().isEmpty())
    }

    @Test
    fun legacyDescriptorWithoutSubscriptionRegistersNothing() {
        val (_, adapter, registry) = rig()

        assertNull(adapter.onDescriptor(descriptor(subscriptionId = null)))
        assertTrue(registry.threads().isEmpty())
    }

    @Test
    fun duplicateAdapterDeliveryReturnsSameRecordAndFetchesOnceOnDownload() {
        val (controller, adapter, _) = rig()

        val first = adapter.onDescriptor(descriptor())
        val second = adapter.onDescriptor(descriptor())

        assertSame(first, second)
        val downloaded = controller.download(1, "txn-1")
        assertSame(first, downloaded)
        assertEquals(InboundMmsTransferState.READY, downloaded?.transferState)
    }

    @Test
    fun unorderedPartsAreSortedBySequenceThroughAdapter() {
        val (_, adapter, _) = rig()

        val record = adapter.deliver(
            senderId = "alice-secret",
            recipientIds = listOf("bob-secret"),
            subscriptionId = 1,
            transactionId = "txn-ord",
            messageId = "msg-ord",
            parts = listOf(
                SequencedMmsPart(7, imagePart()),
                SequencedMmsPart(3, textPart()),
            ),
        )

        assertEquals(listOf(3, 7), record.message.parts.map { it.sequence })
        assertEquals(
            listOf("text/plain", "image/jpeg"),
            displayStateOf(record).previews.map { it.contentType },
        )
    }

    // ------------------------------------------------------------ registry

    @Test
    fun groupAndDirectSharingAParticipantStayDistinctThreads() {
        val (_, adapter, registry) = rig()

        // Group: alice + bob + carol. Direct: alice + bob (shares both).
        adapter.deliver("alice-secret", listOf("bob-secret", "carol-secret"),
            1, "txn-g", "msg-g", parts())
        adapter.deliver("alice-secret", listOf("bob-secret"),
            1, "txn-d", "msg-d", parts())

        val threads = registry.threads()
        assertEquals(2, threads.size)
        assertNotEquals(threads[0].key, threads[1].key)
        assertTrue(threads[0].isGroup)
        assertFalse(threads[1].isGroup)
        assertEquals(3, threads[0].key.participantCount)
        assertEquals(2, threads[1].key.participantCount)
        // MMS keys can never collide with SIP `accountId|remote` keys.
        assertTrue(threads.all { it.key.value.startsWith("mms:") })
        assertTrue(threads.none { it.key.value.contains("|") })
    }

    @Test
    fun sameParticipantsAcrossTransactionsShareOneThreadInOrder() {
        val (_, adapter, registry) = rig()

        adapter.deliver("alice-secret", listOf("bob-secret"), 1, "txn-1", "m1", parts())
        // Recipient/sender roles swapped and order shuffled: same set.
        adapter.deliver("bob-secret", listOf("alice-secret"), 1, "txn-2", "m2", parts())

        val threads = registry.threads()
        assertEquals(1, threads.size)
        assertEquals(
            listOf("txn-1", "txn-2"),
            threads[0].messages.map { it.message.transactionId },
        )
        assertEquals(threads[0].key.value, registry.thread(threads[0].key.value)?.key?.value)
    }

    @Test
    fun sameParticipantsOnAnotherSubscriptionAreAnotherThread() {
        val (_, adapter, registry) = rig()

        adapter.deliver("alice-secret", listOf("bob-secret"), 1, "txn-1", "m1", parts())
        adapter.deliver("alice-secret", listOf("bob-secret"), 2, "txn-1", "m1", parts())

        assertEquals(2, registry.threads().size)
        assertNotEquals(registry.threads()[0].key, registry.threads()[1].key)
    }

    @Test
    fun threadLookupMissesUnknownKey() {
        val (_, adapter, registry) = rig()
        adapter.deliver("alice-secret", listOf("bob-secret"), 1, "txn-1", "m1", parts())

        assertNull(registry.thread("mms:1:deadbeef"))
        assertNull(registry.thread("sip-account|alice"))
    }

    // ------------------------------------------------------ display states

    @Test
    fun pendingRecordOffersDownloadWithBoundedPreviews() {
        val (_, adapter, _) = rig()
        val record = adapter.onDescriptor(descriptor())

        val display = displayStateOf(checkNotNull(record))

        assertEquals(InboundMmsTransferState.PENDING_DOWNLOAD, display.transferState)
        assertEquals(null, display.failure)
        assertEquals(MmsUserAction.DOWNLOAD, display.primaryAction)
        assertEquals(2, display.previews.size)
        assertEquals("text/plain", display.previews[0].contentType)
        assertEquals(5L, display.previews[0].sizeBytes)
        assertEquals("secret-note.txt", display.previews[0].name)
    }

    @Test
    fun readyRecordOffersNoActionAndRetainsBytesThroughRegistry() {
        val fetcher = FakeMmsContentFetcher(
            results = listOf(
                MmsFetchResult.Bytes(byteArrayOf(9)),
                MmsFetchResult.Bytes(byteArrayOf(8, 8)),
            ),
        )
        val (_, adapter, registry) = rig(fetcher)
        val record = adapter.onDescriptor(descriptor())

        val ready = registry.download(checkNotNull(record))
        val display = displayStateOf(checkNotNull(ready))

        assertEquals(InboundMmsTransferState.READY, display.transferState)
        assertEquals(MmsUserAction.NONE, display.primaryAction)
        assertEquals(3L, checkNotNull(ready).retainedByteCount)
        assertEquals(2, fetcher.fetchCount)
    }

    @Test
    fun failedRecordOffersRetryWithCategoryOnly() {
        val fetcher = FakeMmsContentFetcher(
            results = listOf(MmsFetchResult.Failed),
        )
        val (_, adapter, registry) = rig(fetcher)
        val record = adapter.onDescriptor(descriptor())

        val failed = registry.download(checkNotNull(record))
        val display = displayStateOf(checkNotNull(failed))

        assertEquals(InboundMmsTransferState.FAILED, display.transferState)
        assertEquals(MmsTransferFailure.FETCH_FAILED, display.failure)
        assertEquals(MmsUserAction.RETRY, display.primaryAction)
    }

    @Test
    fun unavailableRecordOffersNoAction() {
        val fetcher = FakeMmsContentFetcher(
            results = listOf(MmsFetchResult.AccessRevoked),
        )
        val (_, adapter, registry) = rig(fetcher)
        val record = adapter.onDescriptor(descriptor())

        val unavailable = registry.download(checkNotNull(record))
        val display = displayStateOf(checkNotNull(unavailable))

        assertEquals(InboundMmsTransferState.UNAVAILABLE, display.transferState)
        assertEquals(MmsTransferFailure.ACCESS_REVOKED, display.failure)
        assertEquals(MmsUserAction.NONE, display.primaryAction)
    }

    @Test
    fun threadDisplayStatesFollowMessageOrder() {
        val (_, adapter, registry) = rig()
        adapter.deliver("alice-secret", listOf("bob-secret"), 1, "txn-1", "m1", parts())
        adapter.deliver("alice-secret", listOf("bob-secret"), 1, "txn-2", "m2", parts())

        val states = registry.threads().single().displayStates()

        assertEquals(2, states.size)
        assertTrue(states.all { it.primaryAction == MmsUserAction.DOWNLOAD })
    }

    // ------------------------------------------------------------ no-leak

    @Test
    fun wiringObjectsNeverPrintIdsNamesLocatorsOrText() {
        val (_, adapter, registry) = rig()
        val record = checkNotNull(adapter.onDescriptor(descriptor()))
        val thread = registry.threads().single()
        val display = displayStateOf(record)

        for (secret in listOf(
            "alice-secret", "bob-secret", "carol-secret", "txn-1", "msg-1",
            "secret body", "secret-note.txt", "secret-photo.jpg",
            "content://mms/secret-text",
        )) {
            assertFalse("leaks $secret in record", record.toString().contains(secret))
            assertFalse("leaks $secret in thread", thread.toString().contains(secret))
            assertFalse("leaks $secret in key", thread.key.value.contains(secret))
            assertFalse("leaks $secret in display", display.toString().contains(secret))
            assertFalse("leaks $secret in preview", display.previews[0].toString().contains(secret))
        }
    }
}
