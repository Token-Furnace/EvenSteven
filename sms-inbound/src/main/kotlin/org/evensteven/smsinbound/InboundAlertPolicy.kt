package org.evensteven.smsinbound

/**
 * Independent sender-alert preference for a completed inbound message.
 * Storage and unread state are unaffected by the decision.
 */
enum class InboundAlertMode {
    ALL,
    SAVED_SENDERS_ONLY,
}

/** Contact-resolution outcome known at intake time. */
enum class SenderContactOutcome {
    SAVED,
    UNSAVED,
    LOOKUP_FAILED,
}

/**
 * Pure alert decision. Lookup failure is never treated as a saved contact.
 *
 * ALL preserves existing proof behavior (alert on resolved saved contact).
 * SAVED_SENDERS_ONLY suppresses unsaved/lookup-failed and alerts saved contacts.
 */
fun decideInboundAlert(mode: InboundAlertMode, contact: SenderContactOutcome): Boolean =
    when (mode) {
        InboundAlertMode.ALL -> contact == SenderContactOutcome.SAVED
        InboundAlertMode.SAVED_SENDERS_ONLY -> contact == SenderContactOutcome.SAVED
    }
