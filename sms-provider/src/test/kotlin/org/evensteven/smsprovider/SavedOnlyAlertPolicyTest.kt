package org.evensteven.smsprovider

import org.evensteven.smspersistence.StoredMessage
import org.junit.Assert.*
import org.junit.Test

class SavedOnlyAlertPolicyTest {
    private val sms = StoredMessage(1, "+100", 1, "hello", 10L, 0L)
    private val notifications = mutableListOf<StoredMessage>()
    private var held = true
    private var posting = true
    private var lookup = ContactLookup { ContactResult.Found }
    private val provider = RoleGatedSmsProvider(
        ContactLookup { lookup.lookup(it) }, FakeGateway(), SmsRoleGate { held },
        { notifications += it; posting },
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
}
