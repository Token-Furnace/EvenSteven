package org.evensteven.smsprovider

import org.evensteven.smspersistence.StoredMessage
import org.evensteven.smsinbound.InboundAlertMode
import org.junit.Assert.*
import org.junit.Test

class SavedOnlyAlertPolicyTest {
    private val sms = StoredMessage(1, "+100", 1, "hello", 10L, 0L)
    private val notifications = mutableListOf<StoredMessage>()
    private var held = true
    private var posting = true
    private var lookup = ContactLookup { ContactResult.Found }
    // This suite pins SAVED_SENDERS_ONLY behavior explicitly: the
    // provider default is now ALL (issue #39 single-source semantics).
    private val provider = RoleGatedSmsProvider(
        ContactLookup { lookup.lookup(it) }, FakeGateway(), SmsRoleGate { held },
        { notifications += it; posting },
        alertMode = InboundAlertMode.SAVED_SENDERS_ONLY,
    )

    private fun silent(result: ContactLookup) {
        lookup = result
        val outcome = provider.deliver(sms)
        assertTrue(outcome.stored)
        assertFalse(outcome.notified)
        assertNull(outcome.error)
        assertEquals(listOf(sms), provider.saved())
        assertTrue(provider.unsentNotifications().isEmpty())
        lookup = ContactLookup { ContactResult.Found }
        provider.deliver(sms)
        assertTrue(notifications.isEmpty())
    }

    @Test fun unknownSenderIsStoredSilently() = silent { ContactResult.Missing }
    @Test fun timeoutIsSilent() = silent { ContactResult.TimedOut }
    @Test fun revokedAccessIsSilent() = silent { ContactResult.AccessRevoked }
    @Test fun permissionExceptionIsSilent() = silent { throw SecurityException() }
    @Test fun failingProviderIsSilent() = silent { throw IllegalStateException() }

    @Test fun positiveMatchPostsOncePerMessage() {
        val other = sms.copy(body = "second")
        assertTrue(provider.deliver(sms).notified)
        assertFalse(provider.deliver(sms).notified)
        assertTrue(provider.deliver(other).notified)
        assertEquals(listOf(sms, other), notifications)
    }

    @Test fun deletionBetweenMessagesIsRespected() {
        provider.deliver(sms)
        lookup = ContactLookup { ContactResult.Missing }
        provider.deliver(sms.copy(body = "second"))
        assertEquals(2, provider.saved().size)
        assertEquals(listOf(sms), notifications)
    }

    @Test fun deletionBeforeRetrySuppressesPost() {
        posting = false
        provider.deliver(sms)
        assertEquals(listOf(sms), provider.unsentNotifications())
        lookup = ContactLookup { ContactResult.Missing }
        posting = true
        assertFalse(provider.retryNotifications().single().notified)
        assertTrue(provider.unsentNotifications().isEmpty())
        assertEquals(1, notifications.size)
    }

    @Test fun roleLostDuringLookupBlocksPost() {
        lookup = ContactLookup { held = false; ContactResult.Found }
        assertFalse(provider.deliver(sms).notified)
        assertTrue(notifications.isEmpty())
    }

    // ALL mode (the new provider default): alert regardless of the
    // contact outcome; lookup failure alerts because the mode is ALL,
    // not because failure counts as a saved contact.
    private fun allModeAlerts(result: ContactLookup) {
        val sent = mutableListOf<StoredMessage>()
        val allProvider = RoleGatedSmsProvider(
            result, FakeGateway(), SmsRoleGate { true },
            { sent += it; true },
            alertMode = InboundAlertMode.ALL,
        )
        val outcome = allProvider.deliver(sms)
        assertTrue(outcome.stored)
        assertTrue(outcome.notified)
        assertEquals(listOf(sms), sent)
        assertEquals(listOf(sms), allProvider.saved())
    }

    @Test fun allModeAlertsUnknownSender() = allModeAlerts { ContactResult.Missing }
    @Test fun allModeAlertsOnTimeout() = allModeAlerts { ContactResult.TimedOut }
    @Test fun allModeAlertsOnRevokedAccess() = allModeAlerts { ContactResult.AccessRevoked }
    @Test fun allModeAlertsOnLookupException() = allModeAlerts { throw SecurityException() }

    @Test fun defaultModeIsAll() {
        val sent = mutableListOf<StoredMessage>()
        val defaultProvider = RoleGatedSmsProvider(
            ContactLookup { ContactResult.Missing }, FakeGateway(), SmsRoleGate { true },
            { sent += it; true },
        )
        assertTrue(defaultProvider.deliver(sms).notified)
        assertEquals(listOf(sms), sent)
    }
}
