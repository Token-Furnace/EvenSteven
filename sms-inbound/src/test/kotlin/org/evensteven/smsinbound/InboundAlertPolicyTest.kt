package org.evensteven.smsinbound

import org.evensteven.smsprovider.ContactResult
import org.junit.Assert.assertEquals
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
    fun unsavedSenderAlertsUnderAll() {
        // ALL alerts regardless of the contact outcome (coordinator semantics, issue #39).
        assertTrue(decideInboundAlert(InboundAlertMode.ALL, SenderContactOutcome.UNSAVED))
    }

    @Test
    fun lookupFailureAlertsUnderAllBecauseModeIsAll() {
        // Alerts because the mode is ALL, not because failure counts as saved:
        // the same outcome is suppressed under SAVED_SENDERS_ONLY (above).
        assertTrue(decideInboundAlert(InboundAlertMode.ALL, SenderContactOutcome.LOOKUP_FAILED))
        assertFalse(decideInboundAlert(InboundAlertMode.SAVED_SENDERS_ONLY, SenderContactOutcome.LOOKUP_FAILED))
    }

    @Test
    fun contactResultsMapToOutcomes() {
        assertEquals(SenderContactOutcome.SAVED, ContactResult.Found.toSenderContactOutcome())
        assertEquals(SenderContactOutcome.UNSAVED, ContactResult.Missing.toSenderContactOutcome())
        assertEquals(SenderContactOutcome.LOOKUP_FAILED, ContactResult.TimedOut.toSenderContactOutcome())
        assertEquals(SenderContactOutcome.LOOKUP_FAILED, ContactResult.AccessRevoked.toSenderContactOutcome())
    }

    @Test
    fun persistedPreferenceMapsToModeWithAllAsDefault() {
        assertEquals(InboundAlertMode.ALL, inboundAlertMode(false))
        assertEquals(InboundAlertMode.SAVED_SENDERS_ONLY, inboundAlertMode(true))
    }
}
