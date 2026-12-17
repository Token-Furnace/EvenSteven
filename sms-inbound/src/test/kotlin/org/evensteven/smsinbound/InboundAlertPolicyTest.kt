package org.evensteven.smsinbound

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InboundAlertPolicyTest {

    @Test
    fun savedSenderAlertsOnceUnderSavedSendersOnly() {
        assertTrue(decideInboundAlert(InboundAlertMode.SAVED_SENDERS_ONLY, SenderContactOutcome.SAVED))
    }

    @Test
    fun unsavedSenderSuppressedUnderSavedSendersOnly() {
        assertFalse(decideInboundAlert(InboundAlertMode.SAVED_SENDERS_ONLY, SenderContactOutcome.UNSAVED))
    }

    @Test
    fun lookupFailureSuppressedUnderSavedSendersOnly() {
        // Missing Contacts permission / lookup failure must never be treated as a saved contact.
        assertFalse(decideInboundAlert(InboundAlertMode.SAVED_SENDERS_ONLY, SenderContactOutcome.LOOKUP_FAILED))
    }

    @Test
    fun savedSenderAlertsUnderAll() {
        assertTrue(decideInboundAlert(InboundAlertMode.ALL, SenderContactOutcome.SAVED))
    }

    @Test
    fun unsavedSenderSuppressedUnderAll() {
        // ALL mode unchanged from existing proof behavior: alert requires resolved saved contact.
        assertFalse(decideInboundAlert(InboundAlertMode.ALL, SenderContactOutcome.UNSAVED))
    }

    @Test
    fun lookupFailureSuppressedUnderAll() {
        // Lookup failure is never proof of a saved/known contact; do not alert.
        assertFalse(decideInboundAlert(InboundAlertMode.ALL, SenderContactOutcome.LOOKUP_FAILED))
    }
}
