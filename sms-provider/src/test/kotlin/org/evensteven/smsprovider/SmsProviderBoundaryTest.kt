package org.evensteven.smsprovider

import org.evensteven.smspersistence.StoredMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsProviderBoundaryTest {
    private val savedContact = ContactLookup { ContactResult.Found }
    private val gateway = FakeGateway()
    private var roleHeld = true
    private var notificationsSucceed = true
    private val notifications = mutableListOf<StoredMessage>()
    private val provider = RoleGatedSmsProvider(savedContact,
        gateway = gateway,
        role = SmsRoleGate { roleHeld },
        notify = {
            if (notificationsSucceed) notifications += it
            notificationsSucceed
        },
    )

    private fun message(reference: Int = 1, body: String = "hello") =
        StoredMessage(1, "+100", reference, body, 10L, 0L)

    @Test
    fun ambiguousLookupDoesNotInsertAndRetryReconcilesExistingRow() {
        val sms = message()
        gateway.onFind = { throw ProviderIdentityException("ambiguous provider rows") }
        assertFalse(provider.deliver(sms).stored)
        assertEquals(listOf(sms), provider.outbox())
        assertTrue(provider.saved().isEmpty())
        assertTrue(notifications.isEmpty())

        gateway.onFind = null
        gateway.knownIds[sms] = 42L
        assertEquals(42L, provider.retryOutbox().single().providerId)
        assertEquals(listOf("find:1", "find:1"), gateway.calls)
        assertEquals(listOf(sms), notifications)
        assertTrue(provider.outbox().isEmpty())
    }

    @Test
    fun nonpositiveExistingIdIsNeitherSavedNorMarkedRead() {
        val sms = message()
        gateway.knownIds[sms] = -1L
        assertFalse(provider.deliver(sms).stored)
        assertFalse(provider.markRead(sms))
        assertEquals(listOf("find:1", "find:1"), gateway.calls)
        assertEquals(listOf(sms), provider.outbox())
        assertTrue(provider.saved().isEmpty())
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun invalidInsertReceiptDoesNotAlertOrRepeatInsertAfterReconciliation() {
        val sms = message()
        gateway.insertResults += ProviderInsert.Inserted(0L)
        assertFalse(provider.deliver(sms).stored)
        assertTrue(provider.saved().isEmpty())
        assertTrue(notifications.isEmpty())

        gateway.knownIds[sms] = 7L
        assertEquals(7L, provider.retryOutbox().single().providerId)
        assertEquals(listOf("find:1", "insert:1", "find:1"), gateway.calls)
        assertEquals(listOf(sms), notifications)
    }

    @Test
    fun ambiguousLookupNeverMarksAnyRowRead() {
        gateway.onFind = { throw ProviderIdentityException("ambiguous provider rows") }
        assertFalse(provider.markRead(message()))
        assertEquals(listOf("find:1"), gateway.calls)
    }

    @Test
    fun roleLostDuringReconciliationAvoidsInsert() {
        gateway.onFind = { roleHeld = false }
        assertFalse(provider.deliver(message()).stored)
        assertEquals(listOf("find:1"), gateway.calls)
        assertEquals(listOf(message()), provider.outbox())
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun revokedDuringDuplicateInsertSkipsSecondQuery() {
        gateway.insertResults += ProviderInsert.Duplicate
        gateway.onInsert = { roleHeld = false }
        assertFalse(provider.deliver(message()).stored)
        assertEquals(listOf("find:1", "insert:1"), gateway.calls)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun newDeliveryWhileRevokedDoesNotEnterTheRetryQueue() {
        provider.onRoleLost()
        assertFalse(provider.deliver(message()).stored)
        assertTrue(provider.outbox().isEmpty())
        assertTrue(provider.onRoleRegained())
        assertTrue(provider.retryOutbox().isEmpty())
        assertTrue(gateway.calls.isEmpty())
    }

    @Test
    fun regainRequiresLiveRoleEvenBeforeLossCallback() {
        roleHeld = false
        assertFalse(provider.onRoleRegained())
    }

    @Test
    fun notificationSecurityFailureLatchesLossUntilVerifiedRegain() {
        val guarded = RoleGatedSmsProvider(savedContact, gateway, SmsRoleGate { true },
            { throw SecurityException("role changed") })
        assertTrue(guarded.deliver(message()).stored)
        assertEquals(listOf(message()), guarded.unsentNotifications())
        val before = gateway.calls.toList()
        assertFalse(guarded.markRead(message()))
        assertEquals(before, gateway.calls)
    }

    @Test
    fun deliverStoresAndNotifies() {
        val outcome = provider.deliver(message())
        assertTrue(outcome.stored)
        assertTrue(outcome.notified)
        assertEquals(1L, outcome.providerId)
        assertEquals(listOf(message()), provider.saved())
        assertTrue(provider.outbox().isEmpty())
    }

    @Test
    fun notificationFailureKeepsSavedAndUnsent() {
        notificationsSucceed = false
        val outcome = provider.deliver(message())
        assertTrue(outcome.stored)
        assertFalse(outcome.notified)
        // saved is retained and the unsent notification is queued
        assertEquals(listOf(message()), provider.saved())
        assertEquals(listOf(message()), provider.unsentNotifications())
        notificationsSucceed = true
        val retried = provider.retryNotifications()
        assertTrue(retried.single().notified)
        assertTrue(provider.unsentNotifications().isEmpty())
        assertEquals(listOf(message()), notifications)
    }

    @Test
    fun notificationExceptionIsRetainedNotLost() {
        val failing = RoleGatedSmsProvider(savedContact, gateway,
            SmsRoleGate { true }, notify = { throw IllegalStateException("no notifier") })
        val outcome = failing.deliver(message())
        assertTrue(outcome.stored)
        assertFalse(outcome.notified)
        assertEquals(listOf(message()), failing.saved())
        assertEquals(listOf(message()), failing.unsentNotifications())
    }

    @Test
    fun insertFailureKeepsTheUnsavedMessage() {
        gateway.insertResults += ProviderInsert.Failed("provider unavailable")
        val outcome = provider.deliver(message())
        assertFalse(outcome.stored)
        assertEquals("provider unavailable", outcome.error)
        assertTrue(provider.saved().isEmpty())
        assertEquals(listOf(message()), provider.outbox())
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun retryOutboxRecoversTheInsertFailure() {
        gateway.insertResults += ProviderInsert.Failed("busy")
        provider.deliver(message())
        assertEquals(1, provider.outbox().size)
        val outcomes = provider.retryOutbox()
        assertTrue(outcomes.single().stored)
        assertTrue(outcomes.single().notified)
        assertTrue(provider.outbox().isEmpty())
        assertEquals(1, provider.saved().size)
    }

    @Test
    fun noProviderReadAfterRoleLoss() {
        provider.deliver(message())
        provider.onRoleLost()
        val callsBefore = gateway.calls.size
        assertFalse(provider.markRead(message()))
        assertEquals(callsBefore, gateway.calls.size)
        assertEquals("role not held", provider.deliver(message(2)).error)
        assertEquals(callsBefore, gateway.calls.size)
        assertTrue(provider.retryOutbox().isEmpty())
        assertTrue(provider.retryNotifications().isEmpty())
        assertEquals(callsBefore, gateway.calls.size)
    }

    @Test
    fun savedMessagesSurviveRoleLoss() {
        provider.deliver(message())
        provider.onRoleLost()
        assertEquals(listOf(message()), provider.saved())
    }

    @Test
    fun duplicateInsertDoesNotStoreOrNotifyTwice() {
        gateway.insertResults += ProviderInsert.Duplicate
        gateway.knownIds[message()] = 7L
        val outcome = provider.deliver(message())
        assertTrue(outcome.stored)
        assertEquals(7L, outcome.providerId)
        assertEquals(1, provider.saved().size)
        assertEquals(1, notifications.size)
    }

    @Test
    fun markReadUsesTheProviderOnlyWhileRoleHeld() {
        gateway.knownIds[message()] = 3L
        assertTrue(provider.markRead(message()))
        assertEquals(listOf("find:1", "markRead:3"), gateway.calls)
    }

    @Test
    fun processDeathAfterProviderCommitDoesNotDuplicateInboxRow() {
        val gateway = FakeGateway()
        val journal = InMemoryAckJournal()
        // The provider committed the row, then the process died before the
        // local ACK could be recorded.
        gateway.knownIds[message()] = 1L
        val restarted = RoleGatedSmsProvider(savedContact, gateway,
            SmsRoleGate { true }, { true }, journal)
        val outcome = restarted.deliver(message())
        assertTrue(outcome.stored)
        assertEquals(1L, outcome.providerId)
        assertEquals(1, gateway.knownIds.size)
        // Redelivery reconciles the committed row; it never inserts twice.
        assertEquals(listOf("find:1"), gateway.calls)
    }

    @Test
    fun processDeathAfterProviderCommitDoesNotDuplicateAlert() {
        val gateway = FakeGateway()
        val journal = InMemoryAckJournal()
        var alerts = 0
        val notify: (StoredMessage) -> Boolean = { alerts++; true }
        RoleGatedSmsProvider(savedContact, gateway, SmsRoleGate { true }, notify, journal)
            .deliver(message())
        assertEquals(1, alerts)
        // process death, then redelivery with the same durable journal
        RoleGatedSmsProvider(savedContact, gateway, SmsRoleGate { true }, notify, journal)
            .deliver(message())
        assertEquals(1, alerts)
    }

    @Test
    fun sameBodyDistinctMessagesAreBothPreserved() {
        val gateway = FakeGateway()
        val journal = InMemoryAckJournal()
        val alerts = mutableListOf<StoredMessage>()
        val provider = RoleGatedSmsProvider(savedContact, gateway, SmsRoleGate { true },
            { alerts += it; true }, journal)
        provider.deliver(message(reference = 1, body = "same"))
        provider.deliver(message(reference = 2, body = "same"))
        assertEquals(2, provider.saved().size)
        assertEquals(2, alerts.size)
    }

    @Test
    fun roleLossThenRegainResumesDelivery() {
        var held = true
        val provider = RoleGatedSmsProvider(savedContact, gateway, SmsRoleGate { held }, { true })
        provider.onRoleLost()
        val calls = gateway.calls.size
        assertEquals("role not held", provider.deliver(message()).error)
        assertEquals(calls, gateway.calls.size)
        held = false
        assertFalse(provider.onRoleRegained()) // gate still reports loss
        held = true
        assertTrue(provider.onRoleRegained())
        assertTrue(provider.deliver(message()).stored)
    }

    @Test
    fun securityExceptionDuringInsertStopsWorkAndKeepsTheMessage() {
        gateway.insertThrowsSecurity = true
        val outcome = provider.deliver(message())
        assertFalse(outcome.stored)
        assertEquals(listOf(message()), provider.outbox())
        assertTrue(provider.saved().isEmpty())
        assertTrue(notifications.isEmpty())
        val calls = gateway.calls.size
        assertEquals("role not held", provider.deliver(message(2)).error)
        assertFalse(provider.markRead(message()))
        assertEquals(calls, gateway.calls.size) // no further gateway calls
    }

    @Test
    fun roleLossBetweenLookupAndMarkReadSkipsTheWrite() {
        gateway.knownIds[message()] = 3L
        gateway.onFind = { roleHeld = false }
        assertFalse(provider.markRead(message()))
        assertEquals(listOf("find:1"), gateway.calls) // markRead never called
    }

    @Test
    fun securityExceptionOnLookupStopsTheRead() {
        gateway.findThrowsSecurity = true
        assertFalse(provider.markRead(message()))
        assertEquals(listOf("find:1"), gateway.calls)
    }

    @Test
    fun roleLossDuringReplayKeepsTheRemainingMessages() {
        gateway.insertResults += ProviderInsert.Failed("busy")
        gateway.insertResults += ProviderInsert.Failed("busy")
        provider.deliver(message(reference = 1))
        provider.deliver(message(reference = 2))
        assertEquals(2, provider.outbox().size)
        // Role revoked inside the first replayed gateway call.
        gateway.onInsert = { roleHeld = false }
        gateway.insertThrowsSecurity = true
        val outcomes = provider.retryOutbox()
        assertEquals(2, outcomes.size)
        assertEquals(2, provider.outbox().size) // nothing lost
        assertTrue(provider.saved().isEmpty())
    }

    @Test
    fun roleLossSkipsPostingAndKeepsTheNotificationQueued() {
        notificationsSucceed = false
        provider.deliver(message())
        assertEquals(listOf(message()), provider.unsentNotifications())
        roleHeld = false
        val outcomes = provider.retryNotifications()
        assertEquals(1, outcomes.size)
        assertEquals(listOf(message()), provider.unsentNotifications())
    }

    @Test
    fun nonIdempotentProviderIsReconciledBeforeInsert() {
        gateway.nonIdempotent = true
        RoleGatedSmsProvider(savedContact, gateway, SmsRoleGate { true }, { true },
            InMemoryAckJournal()).deliver(message())
        assertEquals(1, gateway.providerRows.size)
        // Process death before the journal is durable: a fresh empty journal.
        val after = RoleGatedSmsProvider(savedContact, gateway, SmsRoleGate { true },
            { true }, InMemoryAckJournal())
        after.deliver(message())
        assertEquals(1, gateway.providerRows.size) // reconciled, not re-inserted
        assertEquals(1, after.saved().size)
    }

    @Test
    fun duplicateWithoutProviderRowIsNotTreatedAsStored() {
        gateway.insertResults += ProviderInsert.Duplicate
        val outcome = provider.deliver(message())
        assertFalse(outcome.stored)
        assertEquals("duplicate without a provider row", outcome.error)
        assertEquals(listOf(message()), provider.outbox())
        assertTrue(provider.saved().isEmpty())
    }
}

/** Recording fake of the provider gateway with JVM fault injection. */
class FakeGateway : SmsProviderGateway {
    val calls = mutableListOf<String>()
    val insertResults = ArrayDeque<ProviderInsert>()
    val knownIds = mutableMapOf<StoredMessage, Long>()
    /** Every committed provider row, for a non-idempotent provider. */
    val providerRows = mutableListOf<Pair<StoredMessage, Long>>()
    private var nextId = 1L

    /** Every insert creates a new row, as a non-idempotent provider would. */
    var nonIdempotent = false

    /** Runs inside the call, before it returns: models role revocation. */
    var onInsert: (() -> Unit)? = null
    var onFind: (() -> Unit)? = null
    var onMarkRead: (() -> Unit)? = null
    var insertThrowsSecurity = false
    var findThrowsSecurity = false
    var markReadThrowsSecurity = false

    override fun insert(message: StoredMessage): ProviderInsert {
        calls += "insert:${message.reference}"
        onInsert?.invoke()
        if (insertThrowsSecurity) throw SecurityException("role revoked")
        insertResults.removeFirstOrNull()?.let { return it }
        if (!nonIdempotent) {
            knownIds[message]?.let { return ProviderInsert.Duplicate }
        }
        val id = nextId++
        if (nonIdempotent) {
            providerRows += message to id
        } else {
            knownIds[message] = id
        }
        return ProviderInsert.Inserted(id)
    }

    override fun findProviderId(message: StoredMessage): Long? {
        calls += "find:${message.reference}"
        onFind?.invoke()
        if (findThrowsSecurity) throw SecurityException("role revoked")
        return knownIds[message]
            ?: providerRows.firstOrNull { it.first == message }?.second
    }

    override fun markRead(providerId: Long): Boolean {
        calls += "markRead:$providerId"
        onMarkRead?.invoke()
        if (markReadThrowsSecurity) throw SecurityException("role revoked")
        return true
    }
}
