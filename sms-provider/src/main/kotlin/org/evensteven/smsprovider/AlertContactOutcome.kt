package org.evensteven.smsprovider

import org.evensteven.smsinbound.SenderContactOutcome
import org.evensteven.smsinbound.toSenderContactOutcome

/**
 * Resolves the alert-policy contact outcome for [sender]. This replaces
 * the former hardcoded saved-only check: the outcome is fed to the
 * single [org.evensteven.smsinbound.decideInboundAlert] decision, whose
 * mode decides whether an unsaved or failed lookup alerts. A blank
 * sender cannot match a contact; a throwing lookup (for example a
 * missing contacts permission) is a lookup failure, never a saved
 * contact.
 */
internal fun ContactLookup.senderContactOutcome(sender: String): SenderContactOutcome =
    if (sender.isBlank()) {
        SenderContactOutcome.UNSAVED
    } else {
        try {
            lookup(sender).toSenderContactOutcome()
        } catch (_: RuntimeException) {
            SenderContactOutcome.LOOKUP_FAILED
        }
    }
