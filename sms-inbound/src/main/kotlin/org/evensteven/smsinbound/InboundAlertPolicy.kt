package org.evensteven.smsinbound

import org.evensteven.smsprovider.ContactResult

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
    /** Contacts use not agreed to yet: the lookup was skipped on purpose. */
    CONSENT_GATED,
}

/**
 * Pure alert decision — the single source of truth for alert suppression.
 * Rows are explicit so lookup failure is never conflated with a saved
 * contact:
 *
 * | mode | SAVED | UNSAVED | LOOKUP_FAILED | CONSENT_GATED |
 * |---|---|---|---|---|
 * | [InboundAlertMode.ALL] | alert | alert | alert | alert |
 * | [InboundAlertMode.SAVED_SENDERS_ONLY] | alert | suppress | suppress | alert |
 *
 * Under [InboundAlertMode.ALL] the contact outcome is irrelevant: a
 * lookup failure alerts because the mode is ALL, not because failure
 * counts as saved. Under [InboundAlertMode.SAVED_SENDERS_ONLY] only a
 * resolved saved contact alerts; [SenderContactOutcome.LOOKUP_FAILED]
 * (missing contacts permission, timeout, lookup exception) never does.
 * A consent-gated sender may still be saved, so it alerts in both modes:
 * the notice is given without sender or content before the texts
 * agreement (postNoticeWithoutContent).
 */
fun decideInboundAlert(mode: InboundAlertMode, contact: SenderContactOutcome): Boolean =
    when (mode) {
        InboundAlertMode.ALL -> true
        InboundAlertMode.SAVED_SENDERS_ONLY ->
            contact == SenderContactOutcome.SAVED || contact == SenderContactOutcome.CONSENT_GATED
    }

/**
 * Maps a contacts lookup result to the alert-policy outcome. Timeout and
 * revoked access are lookup failures, never a resolved saved contact; a
 * consent-gated lookup is its own outcome so saved-senders-only still
 * alerts for it.
 */
fun ContactResult.toSenderContactOutcome(): SenderContactOutcome = when (this) {
    is ContactResult.Found -> SenderContactOutcome.SAVED
    is ContactResult.Missing -> SenderContactOutcome.UNSAVED
    is ContactResult.TimedOut, is ContactResult.AccessRevoked ->
        SenderContactOutcome.LOOKUP_FAILED
    ContactResult.ConsentGated -> SenderContactOutcome.CONSENT_GATED
}

/**
 * Maps the persisted boolean preference to a mode: `true` (saved senders
 * only) -> [InboundAlertMode.SAVED_SENDERS_ONLY]; `false` (the persisted
 * default) -> [InboundAlertMode.ALL].
 */
fun inboundAlertMode(savedSendersOnly: Boolean): InboundAlertMode =
    if (savedSendersOnly) InboundAlertMode.SAVED_SENDERS_ONLY else InboundAlertMode.ALL
