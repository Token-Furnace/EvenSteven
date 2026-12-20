package org.evensteven.smspersistence

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SmsPersistenceTest {
    private lateinit var database: FakeSqlDatabase
    private lateinit var store: SqliteSmsStore

    @Before
    fun setUp() {
        database = FakeSqlDatabase()
        store = SqliteSmsStore(database)
    }

    @After
    fun tearDown() {
        store.close()
    }

    private fun message(
        subscriptionId: Int = 1,
        sender: String = "+100",
        reference: Int = 1,
        body: String = "hello",
        receivedAt: Long = 10L,
        generation: Long = 0,
        providerId: Long? = null,
    ) = StoredMessage(subscriptionId, sender, reference, body, receivedAt,
        generation, providerId)

    @Test
    fun insertStoresUnreadRow() {
        assertEquals(InsertResult.INSERTED, store.insert(message()))
        assertEquals(1, store.count())
        val row = store.unread().single()
        assertEquals(1, row.message.subscriptionId)
        assertEquals("+100", row.message.sender)
        assertEquals(1, row.message.reference)
        assertEquals("hello", row.message.body)
        assertEquals(10L, row.message.receivedAt)
        assertTrue(row.unread)
    }

    @Test
    fun redeliveryIsIdempotent() {
        assertEquals(InsertResult.INSERTED, store.insert(message()))
        assertEquals(InsertResult.DUPLICATE, store.insert(message()))
        assertEquals(1, store.count())
        assertEquals(1, store.unread().size)
    }

    @Test
    fun redeliveryDoesNotOverwriteTheStoredBody() {
        store.insert(message(body = "first"))
        assertEquals(InsertResult.DUPLICATE, store.insert(message(body = "second")))
        assertEquals("first", store.unread().single().message.body)
    }

    @Test
    fun sameReferenceOnDifferentSubscriptionsIsIsolated() {
        assertEquals(InsertResult.INSERTED, store.insert(message(subscriptionId = 1)))
        assertEquals(InsertResult.INSERTED, store.insert(message(subscriptionId = 2)))
        assertEquals(2, store.count())
        assertEquals(listOf(1), store.unread(1).map { it.message.subscriptionId })
        assertEquals(listOf(2), store.unread(2).map { it.message.subscriptionId })
        assertEquals(2, store.unread().size)
    }

    @Test
    fun differentReferenceOrSenderIsNotADuplicate() {
        store.insert(message(reference = 1))
        store.insert(message(reference = 2))
        store.insert(message(reference = 2, sender = "+200"))
        assertEquals(3, store.count())
    }

    @Test
    fun crashBeforeCommitLeavesNoRow() {
        database.crashBeforeCommit = true
        assertThrows(SimulatedCrash::class.java) { store.insert(message()) }
        assertEquals(0, store.count())
        assertEquals(InsertResult.INSERTED, store.insert(message()))
        assertEquals(1, store.count())
    }

    @Test
    fun crashAfterCommitKeepsExactlyOneRowAndRedeliveryIsDuplicate() {
        database.crashAfterCommit = true
        assertThrows(SimulatedCrash::class.java) { store.insert(message()) }
        assertEquals(1, store.count())
        assertEquals(InsertResult.DUPLICATE, store.insert(message()))
        assertEquals(1, store.count())
    }

    @Test
    fun restartAfterCommitSeesTheRowAndRedeliveryIsDuplicate() {
        assertEquals(InsertResult.INSERTED, store.insert(message()))
        val restarted = SqliteSmsStore(database)
        assertEquals(1, restarted.count())
        assertEquals(InsertResult.DUPLICATE, restarted.insert(message()))
        assertEquals(1, restarted.count())
        restarted.close()
    }

    @Test
    fun alertDoesNotMarkReadOrDeleteTheRow() {
        store.insert(message())
        val id = store.unread().single().id
        store.onAlert(id, shownAt = 99L)
        assertEquals(1, store.count())
        assertEquals(1, store.unread().size)
        assertTrue(database.isUnread(id))
        assertEquals(1, database.alertCount())
    }

    @Test
    fun alertIsRecordedSeparatelyAndReplacedPerMessage() {
        store.insert(message())
        val id = store.unread().single().id
        store.onAlert(id, shownAt = 1L)
        store.onAlert(id, shownAt = 2L)
        assertEquals(1, database.alertCount())
        assertEquals(1, store.count())
    }

    @Test
    fun alertForUnknownMessageDoesNotCreateAnInboundRow() {
        store.onAlert(999L, shownAt = 1L)
        assertEquals(0, store.count())
        assertEquals(0, store.unread().size)
        assertEquals(1, database.alertCount())
    }

    @Test
    fun markReadRemovesFromUnreadButKeepsTheRow() {
        store.insert(message())
        val id = store.unread().single().id
        assertTrue(store.markRead(id))
        assertEquals(0, store.unread().size)
        assertEquals(1, store.count())
        assertFalse(database.isUnread(id))
    }

    @Test
    fun markReadUnknownIdIsFalse() {
        assertFalse(store.markRead(12345L))
    }

    @Test
    fun unreadIsOrderedByInsertionIdOldestArrivalFirst() {
        store.insert(message(reference = 1, receivedAt = 30L))
        store.insert(message(reference = 2, receivedAt = 10L))
        store.insert(message(reference = 3, receivedAt = 20L))
        // Arrival order is the insertion id PRIMARY, oldest first; the wall
        // stamps stay display-only (issue #609): ids 1,2,3 keep arrival order
        // although receivedAt 30,10,20 jumped backwards between arrivals.
        assertEquals(listOf(1L, 2L, 3L), store.unread().map { it.id })
        assertEquals(listOf(30L, 10L, 20L), store.unread().map { it.message.receivedAt })
    }

    @Test
    fun unreadInsertionOrderSurvivesBackwardForwardAndTiedWallJumps() {
        store.insert(message(reference = 1, receivedAt = 100L)) // arrival 1
        store.insert(message(reference = 2, receivedAt = 50L)) // backward jump
        store.insert(message(reference = 3, receivedAt = 1000L)) // forward jump
        store.insert(message(reference = 4, receivedAt = 100L)) // tie with row 1
        assertEquals(listOf(1L, 2L, 3L, 4L), store.unread().map { it.id })
        assertEquals(listOf(100L, 50L, 1000L, 100L),
            store.unread().map { it.message.receivedAt })
    }

    @Test
    fun subscriptionScopedUnreadKeepsGlobalInsertionOrderAcrossClockJumps() {
        store.insert(message(subscriptionId = 1, reference = 1, receivedAt = 30L))
        store.insert(message(subscriptionId = 2, reference = 1, receivedAt = 10L))
        store.insert(message(subscriptionId = 1, reference = 2, receivedAt = 20L))
        assertEquals(listOf(1L, 3L), store.unread(1).map { it.id })
        assertEquals(listOf(2L), store.unread(2).map { it.id })
        assertEquals(listOf(1L, 2L, 3L), store.unread().map { it.id })
    }

    @Test
    fun subscriptionScopedUnreadOnlyReturnsThatSubscription() {
        store.insert(message(subscriptionId = 1, reference = 1))
        store.insert(message(subscriptionId = 1, reference = 2))
        store.insert(message(subscriptionId = 2, reference = 1))
        assertEquals(2, store.unread(1).size)
        assertEquals(1, store.unread(2).size)
        assertTrue(store.unread(3).isEmpty())
        assertNull(store.unread(3).firstOrNull())
    }

    @Test
    fun reusedReferenceWithNewGenerationIsStoredNotLost() {
        assertEquals(InsertResult.INSERTED,
            store.insert(message(reference = 7, body = "old", generation = 0,
                receivedAt = 10L)))
        assertEquals(InsertResult.INSERTED,
            store.insert(message(reference = 7, body = "new", generation = 500,
                receivedAt = 5L))) // backward clock jump between arrivals
        assertEquals(2, store.count())
        // Insertion order (ids 1,2) keeps oldest-first arrival; the wall stamp
        // of the newer arrival is older (issue #609).
        assertEquals(listOf("old", "new"), store.unread().map { it.message.body })
        assertEquals(listOf(1L, 2L), store.unread().map { it.id })
        assertEquals(listOf(10L, 5L), store.unread().map { it.message.receivedAt })
    }

    @Test
    fun sameGenerationIsStillIdempotent() {
        store.insert(message(reference = 7, generation = 5))
        assertEquals(InsertResult.DUPLICATE,
            store.insert(message(reference = 7, generation = 5)))
        assertEquals(1, store.count())
    }

    @Test
    fun completedMarkerIsRecordedAndRestored() {
        val marker = CompletedMarker(1, "+100", 3, generation = 10,
            completedAt = 1000)
        store.recordCompleted(marker)
        assertEquals(listOf(marker), store.completedMarkers(since = 0))
        assertTrue(store.completedMarkers(since = 1001).isEmpty())
    }

    @Test
    fun completedMarkerIsReplacedPerMessageKey() {
        store.recordCompleted(CompletedMarker(1, "+100", 3, 10, completedAt = 100))
        store.recordCompleted(CompletedMarker(1, "+100", 3, 20, completedAt = 200))
        val markers = store.completedMarkers(since = 0)
        assertEquals(1, markers.size)
        assertEquals(200L, markers.single().completedAt)
        assertEquals(20L, markers.single().generation)
    }

    @Test
    fun pruningMarkersNeverDeletesInboundRows() {
        store.insert(message())
        store.recordCompleted(CompletedMarker(1, "+100", 1, 10, completedAt = 100))
        assertEquals(1, store.pruneCompleted(before = 101))
        assertEquals(0, store.completedMarkers(since = 0).size)
        assertEquals(1, store.count())
        assertEquals(1, store.unread().size)
    }

    @Test
    fun markerForOneSubscriptionDoesNotAffectAnother() {
        store.recordCompleted(CompletedMarker(1, "+100", 3, 10, completedAt = 100))
        store.recordCompleted(CompletedMarker(2, "+100", 3, 10, completedAt = 100))
        assertEquals(2, store.completedMarkers(since = 0).size)
    }

    @Test
    fun saveAssembledStoresRowAndMarkerTogether() {
        val marker = CompletedMarker(1, "+100", 12, 0, completedAt = 100)
        assertEquals(InsertResult.INSERTED,
            store.saveAssembled(message(reference = 12), marker))
        assertEquals(1, store.count())
        assertEquals(listOf(marker), store.completedMarkers(since = 0))
    }

    @Test
    fun saveAssembledIsDuplicateForARedeliveredMessage() {
        val marker = CompletedMarker(1, "+100", 1, 0, completedAt = 100)
        store.saveAssembled(message(), marker)
        assertEquals(InsertResult.DUPLICATE,
            store.saveAssembled(message(body = "other"), marker))
        assertEquals(1, store.count())
        assertEquals("hello", store.unread().single().message.body)
    }

    @Test
    fun decideAlertOnlyOncePerMessage() {
        store.insert(message())
        assertTrue(store.decideAlert(message(), shownAt = 10))
        assertFalse(store.decideAlert(message(), shownAt = 11))
        assertEquals(1, store.unread().size)
        assertEquals(1, store.count())
    }

    @Test
    fun decideAlertForUnknownMessageIsFalse() {
        assertFalse(store.decideAlert(message(), shownAt = 10))
    }

    @Test
    fun decideAlertAfterReadIsCanceled() {
        store.insert(message())
        assertTrue(store.decideAlert(message(), shownAt = 10))
        val id = store.unread().single().id
        assertTrue(store.markRead(id))
        assertFalse(store.decideAlert(message(), shownAt = 11))
    }

    @Test
    fun cancelAlertRemovesOnlyTheAlert() {
        store.insert(message())
        assertTrue(store.decideAlert(message(), shownAt = 10))
        assertTrue(store.cancelAlert(message()))
        assertFalse(store.cancelAlert(message()))
        assertEquals(1, store.count())
    }

    @Test
    fun providerIdentityIsStoredAndFound() {
        store.insert(message(providerId = 42))
        val found = store.findByProviderId(42)
        assertEquals(42L, found?.message?.providerId)
        assertEquals("hello", found?.message?.body)
        assertNull(store.findByProviderId(43))
    }
}
