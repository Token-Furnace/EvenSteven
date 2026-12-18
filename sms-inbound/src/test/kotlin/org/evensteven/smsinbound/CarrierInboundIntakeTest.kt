package org.evensteven.smsinbound

import org.evensteven.smsprovider.ContactResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end intake -> store -> alert counts (issue #39): row insertion
 * and alert posting are asserted independently through one path.
 */
class CarrierInboundIntakeTest {
    private var now = 100L
    private val notifications = mutableListOf<AssembledMessage>()
    private val unreadAtNotify = mutableListOf<Int>()

    private fun intake(
        store: InMemorySmsStore,
        mode: InboundAlertMode,
        outcome: SenderContactOutcome,
        journal: PendingJournal? = null,
        notifyResult: Boolean = true,
    ): CarrierInboundIntake = CarrierInboundIntake(
        store = store,
        clock = { now },
        journal = journal,
        alertMode = mode,
        contactLookup = { outcome },
        notify = { message ->
            notifications += message
            unreadAtNotify += store.unread(message.key.subscriptionId).size
            notifyResult
        },
    )

    private fun single(
        sender: String = "+100",
        reference: Int = 1,
        body: String = "hello",
        subscription: Int = 1,
        at: Long = now,
    ) = IncomingPart(subscription, sender, reference, 0, 1, body, at)

    @Test
    fun unsavedSuppressedUnderSavedSendersOnlyStoresOneUnreadRowAndPostsNoAlert() {
        val store = InMemorySmsStore()
        val result = intake(store, InboundAlertMode.SAVED_SENDERS_ONLY, SenderContactOutcome.UNSAVED)
            .accept(single())

        assertTrue(result.rowInserted)
        assertFalse(result.alertPosted)
        assertFalse(result.alertAllowed)
        assertEquals(SenderContactOutcome.UNSAVED, result.contactOutcome)
        assertEquals(1, result.unreadCount)
        assertEquals(1, store.count())
        assertEquals(1, store.unread().size)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun savedAlertedUnderSavedSendersOnlyStoresBeforeAlerting() {
        val store = InMemorySmsStore()
        val result = intake(store, InboundAlertMode.SAVED_SENDERS_ONLY, SenderContactOutcome.SAVED)
            .accept(single())

        assertTrue(result.rowInserted)
        assertTrue(result.alertAllowed)
        assertTrue(result.alertPosted)
        assertEquals(1, result.unreadCount)
        assertEquals(1, store.count())
        assertEquals(listOf("hello"), notifications.map { it.body })
        // Save-unread-before-alert: the row was already unread in the
        // store when the notify lambda ran.
        assertEquals(listOf(1), unreadAtNotify)
    }

    @Test
    fun duplicateDeliveryInsertsOneRowAndAlertsOnce() {
        val store = InMemorySmsStore()
        val intake = intake(store, InboundAlertMode.ALL, SenderContactOutcome.SAVED)
        val part = single()

        assertTrue(intake.accept(part).rowInserted)
        val duplicate = intake.accept(part)

        assertEquals(PartOutcome.DUPLICATE, duplicate.outcome)
        assertFalse(duplicate.rowInserted)
        assertFalse(duplicate.alertPosted)
        assertNull(duplicate.assembled)
        assertEquals(1, duplicate.unreadCount)
        assertEquals(1, store.count())
        assertEquals(1, notifications.size)
    }

    @Test
    fun distinctIdenticalTextsInsertTwoRows() {
        val store = InMemorySmsStore()
        val intake = intake(store, InboundAlertMode.ALL, SenderContactOutcome.SAVED)

        assertTrue(intake.accept(single(reference = 1)).rowInserted)
        now++
        val second = intake.accept(single(reference = 2, at = now))

        assertTrue(second.rowInserted)
        assertTrue(second.alertPosted)
        assertEquals(2, second.unreadCount)
        assertEquals(2, store.count())
        assertEquals(2, notifications.size)
    }

    @Test
    fun reorderedPartsAssembleInIndexOrder() {
        val store = InMemorySmsStore()
        val intake = intake(store, InboundAlertMode.SAVED_SENDERS_ONLY, SenderContactOutcome.SAVED)
        val part0 = IncomingPart(1, "+100", 7, 0, 2, "A", now)
        val part1 = part0.copy(partIndex = 1, body = "B", receivedAt = now + 1)

        val first = intake.accept(part1)
        assertFalse(first.rowInserted)
        assertEquals(0, first.unreadCount)
        now++
        val completed = intake.accept(part0)

        assertTrue(completed.rowInserted)
        assertTrue(completed.alertPosted)
        assertEquals("AB", completed.assembled?.body)
        assertEquals(1, completed.unreadCount)
        assertEquals(1, store.count())
        assertEquals(listOf("AB"), notifications.map { it.body })
    }

    @Test
    fun restartWithFreshIntakeOverSameStoreDoesNotDuplicateRowOrAlert() {
        val store = InMemorySmsStore()
        val part = single()
        assertTrue(
            intake(store, InboundAlertMode.ALL, SenderContactOutcome.SAVED).accept(part).rowInserted
        )

        val restarted = intake(store, InboundAlertMode.ALL, SenderContactOutcome.SAVED)
        val replay = restarted.accept(part)

        assertFalse(replay.rowInserted)
        assertFalse(replay.alertPosted)
        assertEquals(1, store.count())
        assertEquals(1, notifications.size)
        assertEquals(1, restarted.unreadCount())
    }

    @Test
    fun roleLossDiscardsPendingParts() {
        val store = InMemorySmsStore()
        val journal = InMemoryPendingJournal()
        val intake = intake(
            store, InboundAlertMode.ALL, SenderContactOutcome.SAVED, journal = journal,
        )
        val part0 = IncomingPart(1, "+100", 9, 0, 2, "A", now)
        val part1 = part0.copy(partIndex = 1, body = "B", receivedAt = now + 1)
        intake.accept(part0)
        assertEquals(1, journal.pending().size)

        assertTrue(intake.roleLost())
        assertTrue(journal.pending().isEmpty())

        // A fresh intake over the same store/journal cannot complete from
        // the surviving second part alone: the pending part was discarded.
        val restarted = intake(
            store, InboundAlertMode.ALL, SenderContactOutcome.SAVED, journal = journal,
        )
        val orphan = restarted.accept(part1)
        assertFalse(orphan.rowInserted)
        assertNull(orphan.assembled)
        assertEquals(0, store.count())

        assertTrue(restarted.accept(part0).rowInserted)
        assertEquals(listOf("AB"), store.rows.map { it.body })
    }

    @Test
    fun accessRevokedIsSuppressedUnderSavedSendersOnlyAndAlertedUnderAll() {
        val lookup: (String) -> SenderContactOutcome =
            { ContactResult.AccessRevoked.toSenderContactOutcome() }

        val savedOnlyStore = InMemorySmsStore()
        val suppressed = CarrierInboundIntake(
            store = savedOnlyStore,
            clock = { now },
            alertMode = InboundAlertMode.SAVED_SENDERS_ONLY,
            contactLookup = lookup,
            notify = { notifications += it; true },
        ).accept(single())
        assertTrue(suppressed.rowInserted)
        assertEquals(SenderContactOutcome.LOOKUP_FAILED, suppressed.contactOutcome)
        assertFalse(suppressed.alertPosted)
        assertEquals(1, suppressed.unreadCount)
        assertEquals(1, savedOnlyStore.count())

        val allStore = InMemorySmsStore()
        val alerted = CarrierInboundIntake(
            store = allStore,
            clock = { now },
            alertMode = InboundAlertMode.ALL,
            contactLookup = lookup,
            notify = { notifications += it; true },
        ).accept(single())
        assertTrue(alerted.rowInserted)
        assertEquals(SenderContactOutcome.LOOKUP_FAILED, alerted.contactOutcome)
        assertTrue(alerted.alertPosted)
        assertEquals(1, alerted.unreadCount)
        assertEquals(1, allStore.count())
        assertEquals(1, notifications.size)
    }

    @Test
    fun throwingLookupIsLookupFailedNeverSaved() {
        val store = InMemorySmsStore()
        val result = CarrierInboundIntake(
            store = store,
            clock = { now },
            alertMode = InboundAlertMode.SAVED_SENDERS_ONLY,
            contactLookup = { throw SecurityException("contacts permission missing") },
            notify = { notifications += it; true },
        ).accept(single())

        assertTrue(result.rowInserted)
        assertEquals(SenderContactOutcome.LOOKUP_FAILED, result.contactOutcome)
        assertFalse(result.alertPosted)
        assertEquals(1, store.count())
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun failedNotifyLeavesStoredUnreadRow() {
        val store = InMemorySmsStore()
        val result = intake(
            store, InboundAlertMode.ALL, SenderContactOutcome.UNSAVED, notifyResult = false,
        ).accept(single())

        assertTrue(result.rowInserted)
        assertTrue(result.alertAllowed)
        assertFalse(result.alertPosted)
        assertEquals(1, result.unreadCount)
        assertEquals(1, store.count())
        assertEquals(1, store.unread().size)
    }

    @Test
    fun twoSubscriptionsAreIsolated() {
        val store = InMemorySmsStore()
        val intake = intake(store, InboundAlertMode.ALL, SenderContactOutcome.SAVED)

        val first = intake.accept(single(subscription = 1))
        now++
        val second = intake.accept(single(subscription = 2, at = now))

        assertTrue(first.rowInserted)
        assertTrue(second.rowInserted)
        assertEquals(1, first.unreadCount)
        assertEquals(1, second.unreadCount)
        assertEquals(2, store.count())
        assertEquals(1, store.unread(1).size)
        assertEquals(1, store.unread(2).size)
        assertEquals(2, notifications.size)
    }
}
