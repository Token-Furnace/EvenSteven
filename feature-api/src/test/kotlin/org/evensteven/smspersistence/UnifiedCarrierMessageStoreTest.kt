package org.evensteven.smspersistence

import org.evensteven.smsprovider.InboundMmsTransferState
import org.evensteven.smsprovider.MmsPartType
import org.evensteven.smsprovider.MmsThreadKey
import org.evensteven.smsprovider.MmsTransferFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Tests for the unified SMS+MMS thread store (issue #42 / #448, P1-C v1.2.0).
 *
 * Covers chronological SMS+MMS merge, group-MMS thread grouping, idempotent
 * re-import (0 duplicates), inbox vs blocked-folder isolation & unblock
 * promotion, and multi-SIM subscriptionId separation.
 */
class UnifiedCarrierMessageStoreTest {

    private fun newStore(): InMemoryUnifiedCarrierMessageStore =
        InMemoryUnifiedCarrierMessageStore()

    private fun sms(
        subscriptionId: Int = 1,
        providerRowId: Long = 1,
        address: String = "addr-1",
        body: String = "hi",
        receivedAt: Long = 0,
        folder: CarrierFolder = CarrierFolder.INBOX,
        read: Boolean = false,
    ): UnifiedThreadEntry = UnifiedThreadEntry(
        subscriptionId = subscriptionId,
        kind = CarrierMessageKind.SMS,
        providerRowId = providerRowId,
        transactionId = null,
        folder = folder,
        address = address,
        body = body,
        receivedAt = receivedAt,
        read = read,
        attachments = emptyList(),
        threadKey = null,
    )

    private fun mms(
        subscriptionId: Int = 1,
        transactionId: String = "tx-1",
        address: String = "addr-mms",
        body: String = "MMS subject",
        receivedAt: Long = 0,
        participants: List<String> = listOf("p1", "p2"),
        attachments: List<MmsAttachment> = emptyList(),
        folder: CarrierFolder = CarrierFolder.INBOX,
        read: Boolean = false,
    ): UnifiedThreadEntry {
        val threadKey = MmsThreadKey.of(subscriptionId, participants)
        return UnifiedThreadEntry(
            subscriptionId = subscriptionId,
            kind = CarrierMessageKind.MMS,
            providerRowId = null,
            transactionId = transactionId,
            folder = folder,
            address = address,
            body = body,
            receivedAt = receivedAt,
            read = read,
            attachments = attachments,
            threadKey = threadKey,
        )
    }

    private fun attachment(
        sequence: Int = 0,
        type: MmsPartType = MmsPartType.IMAGE,
        contentType: String = "image/jpeg",
        sizeBytes: Long = 123,
        name: String? = "photo.jpg",
        location: String? = "content://loc",
        state: InboundMmsTransferState = InboundMmsTransferState.READY,
        failure: MmsTransferFailure? = null,
    ): MmsAttachment = MmsAttachment(
        sequence = sequence,
        type = type,
        contentType = contentType,
        sizeBytes = sizeBytes,
        name = name,
        location = location,
        downloadState = state,
        failure = failure,
    )

    private fun kindSequence(entries: List<UnifiedThreadEntry>): List<CarrierMessageKind> =
        entries.map { it.kind }

    @Test
    fun chronologicalSmsAndMmsMergeOrdersByReceivedAtRegardlessOfKind() {
        val store = newStore()
        store.importMessage(sms(providerRowId = 3, receivedAt = 300))
        store.importMessage(mms(transactionId = "tx-1", receivedAt = 100))
        store.importMessage(sms(providerRowId = 2, receivedAt = 200))

        val inbox = store.inbox(1)
        assertEquals(3, inbox.size)
        assertEquals(listOf(100L, 200L, 300L), inbox.map { it.receivedAt })
        assertEquals(
            listOf(CarrierMessageKind.MMS, CarrierMessageKind.SMS, CarrierMessageKind.SMS),
            kindSequence(inbox),
        )
        assertEquals("tx-1", inbox[0].transactionId)
        assertEquals(2L, inbox[1].providerRowId)
    }

    @Test
    fun allIncludesBothFoldersWhileInboxExcludesBlocked() {
        val store = newStore()
        store.importMessage(sms(providerRowId = 1))
        store.importMessage(sms(providerRowId = 2, folder = CarrierFolder.BLOCKED))

        assertEquals(2, store.all(1).size)
        assertEquals(1, store.inbox(1).size)
        assertEquals(1L, store.inbox(1)[0].providerRowId)
        assertEquals(1, store.blocked(1).size)
        assertEquals(2L, store.blocked(1)[0].providerRowId)
    }

    @Test
    fun groupMmsThreadGroupingUsesParticipantSetNotOrder() {
        val store = newStore()
        store.importMessage(mms(transactionId = "tx-direct", participants = listOf("a", "b")))
        store.importMessage(mms(transactionId = "tx-group", participants = listOf("a", "b", "c")))
        // Same participant set, different order: same thread key, same thread.
        store.importMessage(mms(transactionId = "tx-group-2", participants = listOf("c", "b", "a")))
        // An SMS must never appear in an MMS thread grouping.
        store.importMessage(sms(providerRowId = 9))

        val threads = store.mmsThreads(1)
        assertEquals(2, threads.size)

        val direct = threads.first { !it.key.isGroup }
        assertFalse(direct.key.isGroup)
        assertEquals(1, direct.entries.size)
        assertTrue(direct.entries.all { !it.isGroupMms })

        val group = threads.first { it.key.isGroup }
        assertTrue(group.key.isGroup)
        assertEquals(2, group.entries.size)
        assertTrue(group.entries.all { it.isGroupMms })
        assertEquals(
            listOf("tx-group", "tx-group-2").sorted(),
            group.entries.map { it.transactionId!! }.sorted(),
        )

        // Thread keys derived from the same participant set are equal.
        assertEquals(
            MmsThreadKey.of(1, listOf("a", "b", "c")),
            MmsThreadKey.of(1, listOf("c", "b", "a")),
        )
        assertNotEquals(
            MmsThreadKey.of(1, listOf("a", "b")),
            MmsThreadKey.of(1, listOf("a", "b", "c")),
        )
    }

    @Test
    fun idempotentReimportNeverDuplicates() {
        val store = newStore()
        val entry = sms(providerRowId = 42, body = "first")

        assertEquals(ImportResult.INSERTED, store.importMessage(entry))
        assertEquals(ImportResult.REIMPORTED, store.importMessage(entry.copy(body = "second")))
        assertEquals(ImportResult.REIMPORTED, store.importMessage(entry.copy(body = "third")))

        assertEquals(1, store.count(1))
        assertEquals(1, store.inbox(1).size)
        assertEquals(1, store.all(1).size)
        val stored = store.entry(entry.ref)
        assertNotNull(stored)
        assertEquals("third", stored!!.body)
    }

    @Test
    fun reimportPreservesBlockedFolder() {
        val store = newStore()
        val entry = sms(providerRowId = 7)
        store.importMessage(entry)
        assertTrue(store.block(entry.ref))

        // Re-sync after upgrade/reinstall: content refreshed, folder stays blocked.
        assertEquals(ImportResult.REIMPORTED, store.importMessage(entry.copy(body = "refreshed")))
        assertEquals(1, store.blocked(1).size)
        assertEquals(0, store.inbox(1).size)
        assertEquals("refreshed", store.blocked(1)[0].body)
    }

    @Test
    fun inboxVsBlockedIsolationAndUnblockPromotion() {
        val store = newStore()
        val entry = sms(providerRowId = 5)
        store.importMessage(entry)

        assertEquals(1, store.inbox(1).size)
        assertEquals(0, store.blocked(1).size)
        assertEquals(1, store.count(1)) // no data loss yet

        assertTrue(store.block(entry.ref))
        assertEquals("blocked message must hide from inbox", 0, store.inbox(1).size)
        assertEquals("blocked message inspectable in Blocked folder", 1, store.blocked(1).size)
        assertEquals("no data loss: still one row", 1, store.count(1))

        // Re-block is idempotent and does not duplicate.
        assertTrue(store.block(entry.ref))
        assertEquals(1, store.count(1))

        assertTrue(store.unblock(entry.ref))
        assertEquals("unblock restores to inbox", 1, store.inbox(1).size)
        assertEquals(0, store.blocked(1).size)
        assertEquals(1, store.count(1))

        // Unblocking an already-inbox entry is idempotent.
        assertTrue(store.unblock(entry.ref))
        assertEquals(1, store.count(1))

        // Blocking/unblocking a nonexistent ref is a no-op, not a failure.
        val missing = CarrierMessageRef(1, CarrierMessageKind.SMS, 999, null)
        assertFalse(store.block(missing))
        assertFalse(store.unblock(missing))
        assertEquals(1, store.count(1))
    }

    @Test
    fun multiSimSubscriptionIdsAreIsolated() {
        val store = newStore()
        store.importMessage(sms(subscriptionId = 1, providerRowId = 10, body = "sim-one"))
        store.importMessage(sms(subscriptionId = 2, providerRowId = 20, body = "sim-two"))
        store.importMessage(mms(subscriptionId = 2, transactionId = "tx-sim2", body = "sim-two-mms"))

        assertEquals(1, store.all(1).size)
        assertEquals("sim-one", store.all(1)[0].body)
        assertEquals(2, store.all(2).size)
        assertEquals(
            listOf("sim-two", "sim-two-mms"),
            store.all(2).map { it.body ?: "" }.sorted(),
        )
        assertEquals(1, store.inbox(1).size)
        assertEquals(2, store.inbox(2).size)
        assertEquals(3, store.count()) // both subscriptions
        assertEquals(1, store.count(subscriptionId = 1))
        assertEquals(2, store.count(subscriptionId = 2))

        // Entry lookup is subscription-scoped.
        assertEquals(10L, store.entry(CarrierMessageRef(1, CarrierMessageKind.SMS, 10, null))!!.providerRowId)
        assertEquals(20L, store.entry(CarrierMessageRef(2, CarrierMessageKind.SMS, 20, null))!!.providerRowId)
        assertNull(store.entry(CarrierMessageRef(1, CarrierMessageKind.SMS, 20, null)))
    }

    @Test
    fun markReadAndDeleteWork() {
        val store = newStore()
        val entry = sms(providerRowId = 1)
        store.importMessage(entry)

        assertTrue(store.markRead(entry.ref))
        assertTrue(store.entry(entry.ref)!!.read)
        // Idempotent re-mark.
        assertTrue(store.markRead(entry.ref, true))
        assertTrue(store.entry(entry.ref)!!.read)
        assertTrue(store.markRead(entry.ref, false))
        assertFalse(store.entry(entry.ref)!!.read)

        assertTrue(store.delete(entry.ref))
        assertNull(store.entry(entry.ref))
        assertEquals(0, store.count(1))
        assertFalse(store.delete(entry.ref)) // already gone
    }

    @Test
    fun emptyStoreReturnsEmptyLists() {
        val store = newStore()
        assertTrue(store.all(1).isEmpty())
        assertTrue(store.inbox(1).isEmpty())
        assertTrue(store.blocked(1).isEmpty())
        assertTrue(store.mmsThreads(1).isEmpty())
        assertEquals(0, store.count())
    }

    @Test
    fun toStringNeverLeaksBodyAddressPartNameOrLocator() {
        val entry = mms(
            transactionId = "tx-secret",
            body = "secret body text",
            address = "secret-address",
            attachments = listOf(
                attachment(name = "secret-photo.jpg", location = "content://secret/loc"),
            ),
        )
        val rendered = entry.toString()
        assertFalse(rendered.contains("secret body text"))
        assertFalse(rendered.contains("secret-address"))
        assertFalse(rendered.contains("secret-photo.jpg"))
        assertFalse(rendered.contains("content://secret/loc"))
        assertTrue(rendered.contains("attachmentCount=1"))
        assertTrue(rendered.contains("mms:")) // thread key is a hash, safe to print

        // Attachment descriptors print presence only, never names or locators.
        val attachmentRendered = entry.attachments[0].toString()
        assertFalse(attachmentRendered.contains("secret-photo.jpg"))
        assertFalse(attachmentRendered.contains("content://secret/loc"))
        assertTrue(attachmentRendered.contains("namePresent=true"))
        assertTrue(attachmentRendered.contains("locationPresent=true"))
    }

    @Test
    fun mmsThreadKeyIsGroupByParticipantCount() {
        assertFalse(MmsThreadKey.of(1, listOf("a", "b")).isGroup)
        assertTrue(MmsThreadKey.of(1, listOf("a", "b", "c")).isGroup)
        assertTrue(MmsThreadKey.of(1, listOf("a", "b", "c", "d")).isGroup)
        assertEquals(
            MmsThreadKey.of(1, listOf("b", "a")).value,
            MmsThreadKey.of(1, listOf("a", "b")).value,
        )
    }

    @Test
    fun invalidRefRejected() {
        expectIllegalArgument { CarrierMessageRef(1, CarrierMessageKind.SMS, null, null) }
        expectIllegalArgument { CarrierMessageRef(1, CarrierMessageKind.SMS, 1L, "tx") }
        expectIllegalArgument { CarrierMessageRef(1, CarrierMessageKind.MMS, null, null) }
        expectIllegalArgument { CarrierMessageRef(1, CarrierMessageKind.MMS, 1L, null) }
        expectIllegalArgument { CarrierMessageRef(-1, CarrierMessageKind.SMS, 1L, null) }
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }
}
