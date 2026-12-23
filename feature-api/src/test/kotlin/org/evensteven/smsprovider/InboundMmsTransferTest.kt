package org.evensteven.smsprovider

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the issue #42 residual inbound layer: message ordering and
 * previews, thread keys, transfer controller de-duplication/gating/caps
 * and the no-leak convention, all against a fake fetcher.
 */
class InboundMmsTransferTest {

    private class FakeFetcher(
        var handler: (MmsPart) -> MmsFetchResult =
            { MmsFetchResult.Bytes(byteArrayOf(1, 2, 3)) },
    ) : MmsContentFetcher {
        var calls = 0
        val fetched = mutableListOf<MmsPart>()

        override fun fetch(part: MmsPart): MmsFetchResult {
            calls++
            fetched += part
            return handler(part)
        }
    }

    private fun textPart(size: Long = 5): MmsPart = MmsPart(
        MmsPartType.TEXT,
        "text/plain",
        size,
        name = "secret-note.txt",
        location = "content://mms/secret-text",
        text = "secret body",
    )

    private fun imagePart(size: Long = 6): MmsPart = MmsPart(
        MmsPartType.IMAGE,
        "image/jpeg",
        size,
        name = "secret-photo.jpg",
        location = "content://mms/secret-photo",
    )

    private fun message(
        senderId: String = "alice-secret",
        recipientIds: List<String> = listOf("bob-secret"),
        subscriptionId: Int = 1,
        transactionId: String = "txn-secret-1",
        parts: List<SequencedMmsPart> = listOf(
            SequencedMmsPart(0, textPart()),
            SequencedMmsPart(1, imagePart()),
        ),
    ): InboundMmsMessage = InboundMmsMessage.create(
        senderId = senderId,
        recipientIds = recipientIds,
        subscriptionId = subscriptionId,
        transactionId = transactionId,
        messageId = "msg-secret-1",
        parts = parts,
    )

    private fun controller(
        fetcher: FakeFetcher,
        maxPartBytes: Long = 100,
        maxMessageBytes: Long = 1_000,
        gate: () -> Boolean = { true },
        released: MutableList<InboundMmsMessage> = mutableListOf(),
        releaseTempOverride: ((InboundMmsMessage) -> Unit)? = null,
        logs: MutableList<String> = mutableListOf(),
    ): MmsTransferController = MmsTransferController(
        fetcher = fetcher,
        maxPartBytes = maxPartBytes,
        maxMessageBytes = maxMessageBytes,
        accessGate = gate,
        releaseTemp = releaseTempOverride ?: { released += it },
        log = { logs += it },
    )

    // ---- ordering, previews, construction ----

    @Test
    fun mixedPartOrderIsPreservedBySequence() {
        val msg = message(
            parts = listOf(
                SequencedMmsPart(7, imagePart()),
                SequencedMmsPart(3, textPart()),
            ),
        )

        assertEquals(listOf(3, 7), msg.parts.map { it.sequence })
        assertEquals(
            listOf(MmsPartType.TEXT, MmsPartType.IMAGE),
            msg.parts.map { it.part.type },
        )
        assertEquals(listOf(3, 7), msg.preview().map { it.sequence })
    }

    @Test
    fun directConstructorRequiresAscendingDistinctSequences() {
        assertThrows(IllegalArgumentException::class.java) {
            InboundMmsMessage(
                senderId = "alice-secret",
                recipientIds = listOf("bob-secret"),
                subscriptionId = 1,
                transactionId = "txn-secret-1",
                messageId = "msg-secret-1",
                parts = listOf(
                    SequencedMmsPart(1, imagePart()),
                    SequencedMmsPart(0, textPart()),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            message(
                parts = listOf(
                    SequencedMmsPart(0, textPart()),
                    SequencedMmsPart(0, imagePart()),
                ),
            )
        }
    }

    @Test
    fun previewExposesOnlyContentTypeSizeAndName() {
        val preview = message().preview()

        assertEquals(2, preview.size)
        assertEquals("text/plain", preview[0].contentType)
        assertEquals(5L, preview[0].sizeBytes)
        assertEquals("secret-note.txt", preview[0].name)
        assertEquals("image/jpeg", preview[1].contentType)
        assertEquals(6L, preview[1].sizeBytes)
        assertEquals("secret-photo.jpg", preview[1].name)
    }

    @Test
    fun participantsAreSenderThenRecipientsDeduplicated() {
        val msg = message(
            recipientIds = listOf("bob-secret", "alice-secret", "bob-secret"),
        )

        assertEquals(listOf("alice-secret", "bob-secret"), msg.participants)
    }

    // ---- thread keys ----

    @Test
    fun groupAndDirectSharingAParticipantHaveDistinctKeys() {
        val direct = MmsThreadKey.of(1, listOf("alice-secret", "bob-secret"))
        val group = MmsThreadKey.of(
            1, listOf("alice-secret", "bob-secret", "carol-secret"))

        assertNotEquals(direct, group)
        assertNotEquals(direct.value, group.value)
        assertFalse(direct.isGroup)
        assertTrue(group.isGroup)
    }

    @Test
    fun sameParticipantsInDifferentOrderHaveTheSameKey() {
        val first = MmsThreadKey.of(1, listOf("alice-secret", "bob-secret"))
        val second = MmsThreadKey.of(1, listOf("bob-secret", "alice-secret"))
        val duplicated = MmsThreadKey.of(
            1, listOf("bob-secret", "alice-secret", "bob-secret"))

        assertEquals(first, second)
        assertEquals(first.value, second.value)
        assertEquals(first, duplicated)
        assertTrue(first.value.startsWith("mms:1:"))
    }

    @Test
    fun threadKeyDependsOnSubscriptionAndNeverPrintsParticipants() {
        val sub1 = MmsThreadKey.fromMessage(message(subscriptionId = 1))
        val sub2 = MmsThreadKey.fromMessage(message(subscriptionId = 2))

        assertNotEquals(sub1, sub2)
        assertFalse(sub1.value.contains("alice-secret"))
        assertFalse(sub1.value.contains("bob-secret"))
        assertFalse(sub1.toString().contains("alice-secret"))
    }

    // ---- descriptor conversion ----

    @Test
    fun fromDescriptorBuildsMessageWithSenderRecipientsAndSubscription() {
        val descriptor = InboundMmsDescriptor(
            transactionId = "txn-secret-1",
            messageId = "msg-secret-1",
            headers = MmsHeaders(recipientIds = listOf("bob-secret")),
            parts = listOf(textPart()),
            senderId = "alice-secret",
            subscriptionId = 4,
        )

        val msg = InboundMmsMessage.fromDescriptor(descriptor)

        assertEquals("alice-secret", msg?.senderId)
        assertEquals(listOf("bob-secret"), msg?.recipientIds)
        assertEquals(4, msg?.subscriptionId)
        assertEquals(listOf(0), msg?.parts?.map { it.sequence })
        assertEquals(
            InboundMmsTransferState.PENDING_DOWNLOAD, msg?.transferState)
    }

    @Test
    fun fromDescriptorRefusesLegacyDescriptorsWithoutSenderOrSubscription() {
        val noSender = InboundMmsDescriptor(
            transactionId = "txn-secret-1",
            messageId = "msg-secret-1",
            headers = MmsHeaders(recipientIds = listOf("bob-secret")),
            parts = listOf(textPart()),
            subscriptionId = 4,
        )
        val noSubscription = noSender.copy(
            senderId = "alice-secret", subscriptionId = null)

        assertNull(InboundMmsMessage.fromDescriptor(noSender))
        assertNull(InboundMmsMessage.fromDescriptor(noSubscription))
    }

    // ---- transfer controller: dedupe ----

    @Test
    fun duplicateDeliveryReturnsExistingRecordAndFetchesOnce() {
        val fetcher = FakeFetcher()
        val controller = controller(fetcher)
        val first = controller.onDelivery(message())
        val downloaded = controller.download(1, "txn-secret-1")
        assertEquals(InboundMmsTransferState.READY, downloaded?.transferState)
        val callsAfterFirst = fetcher.calls

        val duplicate = controller.onDelivery(message())
        val redownloaded = controller.download(1, "txn-secret-1")

        assertSame(first, duplicate)
        assertSame(first, redownloaded)
        assertEquals(1, controller.records().size)
        assertEquals(callsAfterFirst, fetcher.calls)
    }

    @Test
    fun distinctTransactionForSameParticipantsIsASeparateRecord() {
        val fetcher = FakeFetcher()
        val controller = controller(fetcher)
        val first = controller.onDelivery(message())
        val second = controller.onDelivery(
            message(transactionId = "txn-secret-2"))

        assertNotSame(first, second)
        assertEquals(2, controller.records().size)
        assertSame(first, controller.record(1, "txn-secret-1"))
        assertSame(second, controller.record(1, "txn-secret-2"))
    }

    @Test
    fun sameTransactionOnAnotherSubscriptionIsASeparateRecord() {
        val fetcher = FakeFetcher()
        val controller = controller(fetcher)
        val first = controller.onDelivery(message(subscriptionId = 1))
        val second = controller.onDelivery(message(subscriptionId = 2))

        assertNotSame(first, second)
        assertEquals(2, controller.records().size)
    }

    // ---- transfer controller: success and caps ----

    @Test
    fun readyDownloadRetainsBoundedBytesInSequenceOrder() {
        val fetcher = FakeFetcher { part ->
            if (part.type == MmsPartType.TEXT) {
                MmsFetchResult.Bytes(byteArrayOf(9, 8))
            } else {
                MmsFetchResult.Bytes(byteArrayOf(7))
            }
        }
        val controller = controller(fetcher)
        val msg = message(
            parts = listOf(
                SequencedMmsPart(1, imagePart()),
                SequencedMmsPart(0, textPart()),
            ),
        )
        val record = controller.onDelivery(msg)

        val done = controller.download(1, "txn-secret-1")

        assertSame(record, done)
        assertEquals(InboundMmsTransferState.READY, done?.transferState)
        assertNull(done?.failure)
        assertEquals(3L, done?.retainedByteCount)
        assertArrayEquals(byteArrayOf(9, 8), done?.bytesForSequence(0))
        assertArrayEquals(byteArrayOf(7), done?.bytesForSequence(1))
        assertEquals(
            listOf(MmsPartType.TEXT, MmsPartType.IMAGE),
            fetcher.fetched.map { it.type },
        )
    }

    @Test
    fun oversizePartFetchFailsAndRetainsNothing() {
        val fetcher = FakeFetcher {
            MmsFetchResult.Bytes(ByteArray(101))
        }
        val controller = controller(fetcher, maxPartBytes = 100)
        controller.onDelivery(message(parts = listOf(
            SequencedMmsPart(0, textPart()))))

        val done = controller.download(1, "txn-secret-1")

        assertEquals(InboundMmsTransferState.FAILED, done?.transferState)
        assertEquals(MmsTransferFailure.PART_TOO_LARGE, done?.failure)
        assertEquals(0L, done?.retainedByteCount)
        assertNull(done?.bytesForSequence(0))
    }

    @Test
    fun oversizeMessageFetchFailsAndRetainsNothing() {
        val fetcher = FakeFetcher {
            MmsFetchResult.Bytes(ByteArray(60))
        }
        val controller = controller(
            fetcher, maxPartBytes = 100, maxMessageBytes = 100)
        controller.onDelivery(message())

        val done = controller.download(1, "txn-secret-1")

        assertEquals(InboundMmsTransferState.FAILED, done?.transferState)
        assertEquals(MmsTransferFailure.MESSAGE_TOO_LARGE, done?.failure)
        assertEquals(0L, done?.retainedByteCount)
    }

    @Test
    fun genericFailureCanBeRetriedExplicitly() {
        val fetcher = FakeFetcher { MmsFetchResult.Failed }
        val controller = controller(fetcher)
        controller.onDelivery(message(parts = listOf(
            SequencedMmsPart(0, textPart()))))

        val failed = controller.download(1, "txn-secret-1")
        assertEquals(InboundMmsTransferState.FAILED, failed?.transferState)
        assertEquals(MmsTransferFailure.FETCH_FAILED, failed?.failure)

        fetcher.handler = { MmsFetchResult.Bytes(byteArrayOf(1)) }
        val retried = controller.download(1, "txn-secret-1")
        assertEquals(InboundMmsTransferState.READY, retried?.transferState)
    }

    @Test
    fun fetcherThrowingIsCollapsedToFetchFailed() {
        val fetcher = FakeFetcher {
            throw RuntimeException("secret exception text")
        }
        val controller = controller(fetcher)
        controller.onDelivery(message(parts = listOf(
            SequencedMmsPart(0, textPart()))))

        val done = controller.download(1, "txn-secret-1")

        assertEquals(InboundMmsTransferState.FAILED, done?.transferState)
        assertEquals(MmsTransferFailure.FETCH_FAILED, done?.failure)
        assertFalse(done.toString().contains("secret exception"))
    }

    // ---- transfer controller: interrupt/cancel/revoke ----

    @Test
    fun interruptedDownloadFailsDiscardsPartialsAndReleasesTempOnce() {
        var partNumber = 0
        val fetcher = FakeFetcher {
            partNumber++
            if (partNumber == 1) {
                MmsFetchResult.Bytes(byteArrayOf(1, 2))
            } else {
                MmsFetchResult.Interrupted
            }
        }
        val released = mutableListOf<InboundMmsMessage>()
        val controller = controller(fetcher, released = released)
        controller.onDelivery(message())

        val done = controller.download(1, "txn-secret-1")

        assertEquals(InboundMmsTransferState.FAILED, done?.transferState)
        assertEquals(MmsTransferFailure.INTERRUPTED, done?.failure)
        assertEquals(0L, done?.retainedByteCount)
        assertEquals(1, released.size)

        // A later interrupt attempt must not release again.
        controller.interrupt(1, "txn-secret-1")
        assertEquals(1, released.size)
        assertEquals(MmsTransferFailure.INTERRUPTED, done?.failure)
    }

    @Test
    fun aForgottenRecordIsGoneWithItsTempStorageAndOnlyIt() {
        val released = mutableListOf<InboundMmsMessage>()
        val controller = controller(FakeFetcher(), released = released)
        controller.onDelivery(message())
        controller.onDelivery(message(transactionId = "txn-2"))

        assertTrue(controller.forget(1, "txn-secret-1"))

        assertEquals(null, controller.record(1, "txn-secret-1"))
        assertEquals(1, released.size)
        assertEquals("txn-2", controller.records().single().message.transactionId)
        assertFalse(controller.forget(1, "txn-secret-1"))
    }

    @Test
    fun cleanupFailureLogsCategoryOnce() {
        // J4 (S25): a throwing temp release must log its category once
        // (exception class only, never exception text) and the release
        // must still be counted exactly once.
        val logs = mutableListOf<String>()
        var releaseAttempts = 0
        val controller = controller(
            FakeFetcher(),
            releaseTempOverride = {
                releaseAttempts++
                throw RuntimeException("secret cleanup detail")
            },
            logs = logs,
        )
        controller.onDelivery(message())

        assertTrue(controller.releaseTemp(1, "txn-secret-1"))
        assertEquals(1, releaseAttempts)
        assertEquals(
            listOf("CLEANUP_FAILED category=release_temp error=RuntimeException"),
            logs,
        )
        assertFalse(logs.single().contains("secret"))

        // Already released: no second attempt, no second log line.
        assertFalse(controller.releaseTemp(1, "txn-secret-1"))
        assertEquals(1, releaseAttempts)
        assertEquals(1, logs.size)
    }

    @Test
    fun cancelledDownloadFailsAndReleasesTempOnce() {
        val fetcher = FakeFetcher { MmsFetchResult.Cancelled }
        val released = mutableListOf<InboundMmsMessage>()
        val controller = controller(fetcher, released = released)
        controller.onDelivery(message())

        val done = controller.download(1, "txn-secret-1")

        assertEquals(InboundMmsTransferState.FAILED, done?.transferState)
        assertEquals(MmsTransferFailure.CANCELLED, done?.failure)
        assertEquals(1, released.size)
    }

    @Test
    fun cancelOfPendingMessageReleasesTempExactlyOnce() {
        val fetcher = FakeFetcher()
        val released = mutableListOf<InboundMmsMessage>()
        val controller = controller(fetcher, released = released)
        controller.onDelivery(message())

        val cancelled = controller.cancel(1, "txn-secret-1")
        controller.cancel(1, "txn-secret-1")

        assertEquals(InboundMmsTransferState.FAILED, cancelled?.transferState)
        assertEquals(MmsTransferFailure.CANCELLED, cancelled?.failure)
        assertEquals(0, fetcher.calls)
        assertEquals(1, released.size)
    }

    @Test
    fun cancelDuringFetchIsNotOverwrittenByTheFetchResult() {
        val released = mutableListOf<InboundMmsMessage>()
        var controllerRef: MmsTransferController? = null
        val fetcher = FakeFetcher {
            checkNotNull(controllerRef).cancel(1, "txn-secret-1")
            MmsFetchResult.Bytes(byteArrayOf(1, 2, 3))
        }
        val controller = controller(fetcher, released = released)
        controllerRef = controller
        controller.onDelivery(message())

        val done = controller.download(1, "txn-secret-1")

        assertEquals(InboundMmsTransferState.FAILED, done?.transferState)
        assertEquals(MmsTransferFailure.CANCELLED, done?.failure)
        assertEquals(0L, done?.retainedByteCount)
        assertEquals(1, released.size)
        assertEquals(1, fetcher.calls)
    }

    @Test
    fun revokedGateYieldsUnavailableWithoutAnyFetch() {
        val fetcher = FakeFetcher()
        val controller = controller(fetcher, gate = { false })
        controller.onDelivery(message())

        val done = controller.download(1, "txn-secret-1")

        assertEquals(InboundMmsTransferState.UNAVAILABLE, done?.transferState)
        assertEquals(MmsTransferFailure.ACCESS_REVOKED, done?.failure)
        assertEquals(0, fetcher.calls)
        assertEquals(0L, done?.retainedByteCount)
    }

    @Test
    fun fetcherAccessRevokedYieldsUnavailableAndRetainsNothing() {
        val fetcher = FakeFetcher { MmsFetchResult.AccessRevoked }
        val controller = controller(fetcher)
        controller.onDelivery(message())

        val done = controller.download(1, "txn-secret-1")

        assertEquals(InboundMmsTransferState.UNAVAILABLE, done?.transferState)
        assertEquals(MmsTransferFailure.ACCESS_REVOKED, done?.failure)
        assertEquals(0L, done?.retainedByteCount)
    }

    @Test
    fun releaseTempCallbackRunsAtMostOncePerRecord() {
        val fetcher = FakeFetcher()
        val released = mutableListOf<InboundMmsMessage>()
        val controller = controller(fetcher, released = released)
        controller.onDelivery(message())

        assertTrue(controller.releaseTemp(1, "txn-secret-1"))
        assertFalse(controller.releaseTemp(1, "txn-secret-1"))
        assertFalse(controller.releaseTemp(1, "txn-unknown"))
        assertEquals(1, released.size)
    }

    // ---- unsupported content + no-leak ----

    @Test
    fun unsupportedContentTypesFallOutsideTheAllowlist() {
        assertTrue(MmsSupportedPartContent.isSupported("text/plain"))
        assertTrue(MmsSupportedPartContent.isSupported("image/png"))
        assertTrue(MmsSupportedPartContent.isSupported("audio/mpeg"))
        assertTrue(MmsSupportedPartContent.isSupported("video/mp4"))
        assertFalse(MmsSupportedPartContent.isSupported("application/smil"))
        assertFalse(MmsSupportedPartContent.isSupported("text/html"))
        assertFalse(MmsSupportedPartContent.isSupported("image/*"))
        assertFalse(MmsSupportedPartContent.isSupported("image/"))
        assertFalse(MmsSupportedPartContent.isSupported("not-a-mime-type"))
    }

    @Test
    fun nothingPrintsBodyRecipientNameLocatorOrIdentity() {
        val fetcher = FakeFetcher {
            MmsFetchResult.Bytes(byteArrayOf(4, 2))
        }
        val controller = controller(fetcher)
        val msg = message(
            parts = listOf(
                SequencedMmsPart(0, textPart()),
                SequencedMmsPart(1, imagePart()),
            ),
        )
        val record = controller.onDelivery(msg)
        val done = controller.download(1, "txn-secret-1")
        val rendered = listOf(
            msg.toString(),
            record.toString(),
            done.toString(),
            msg.preview().toString(),
            msg.parts.toString(),
            msg.parts.map { it.part }.toString(),
            MmsThreadKey.fromMessage(msg).toString(),
            MmsTransferFailure.FETCH_FAILED.toString(),
            MmsFetchResult.Bytes(byteArrayOf(1)).toString(),
        )

        val secrets = listOf(
            "secret body",
            "alice-secret",
            "bob-secret",
            "secret-note.txt",
            "secret-photo.jpg",
            "content://mms/secret-text",
            "content://mms/secret-photo",
            "txn-secret-1",
            "msg-secret-1",
        )
        for (text in rendered) {
            for (secret in secrets) {
                assertFalse("$secret leaked into: $text", text.contains(secret))
            }
        }
    }
}
