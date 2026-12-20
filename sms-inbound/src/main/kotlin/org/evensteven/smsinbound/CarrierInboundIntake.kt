package org.evensteven.smsinbound

import org.evensteven.smspersistence.SmsStore

/**
 * Outcome of one part submitted to [CarrierInboundIntake]. Row insertion,
 * alert posting and unread count are reported separately so callers (and
 * tests) can assert them independently: a suppressed message is still a
 * stored unread row, and [unreadCount] is scoped to the part's
 * subscription.
 */
data class CarrierInboundResult(
    val outcome: PartOutcome,
    val assembled: AssembledMessage? = null,
    val rowInserted: Boolean = false,
    val alertPosted: Boolean = false,
    /** Policy decision for a newly inserted row; false when nothing was inserted. */
    val alertAllowed: Boolean = false,
    /** Contact outcome at completion; null when nothing was inserted. */
    val contactOutcome: SenderContactOutcome? = null,
    val unreadCount: Int = 0,
)

/**
 * Pure end-to-end inbound orchestration (issue #39): multipart assembly
 * and durable storage through [PersistentInboundAssembler]/[SmsStore],
 * then the single alert decision through [decideInboundAlert].
 *
 * Ordering is save-unread-before-alert: the assembler only returns a
 * completed message after its unread row is committed to the store, and
 * the [notify] lambda runs strictly after that commit. Suppression under
 * [InboundAlertMode.SAVED_SENDERS_ONLY] never removes or reads the row.
 *
 * [contactLookup] runs only at completion. A throwing lookup is treated
 * as [SenderContactOutcome.LOOKUP_FAILED] (never as a saved contact).
 * [notify] returning false or throwing a [RuntimeException] leaves the
 * stored unread row in place and reports `alertPosted = false`.
 *
 * No Android types and no release wiring: the caller supplies the store
 * and mode. The persisted-preference wiring point is this constructor's
 * [alertMode] parameter (see `inboundAlertMode(savedSendersOnly)`).
 */
class CarrierInboundIntake(
    private val store: SmsStore,
    config: InboundConfig = InboundConfig(),
    clock: () -> Long = { 0L },
    journal: PendingJournal? = null,
    /** Monotonic clock for TTL decisions; falls back to [clock] when unset. */
    elapsedClock: () -> Long = { 0L },
    private val alertMode: InboundAlertMode = InboundAlertMode.ALL,
    private val contactLookup: (String) -> SenderContactOutcome = { SenderContactOutcome.UNSAVED },
    private val notify: (AssembledMessage) -> Boolean = { true },
) {
    private val assembler = PersistentInboundAssembler(store, config, clock, journal, elapsedClock)

    @Synchronized
    fun accept(part: IncomingPart): CarrierInboundResult {
        val result = assembler.submit(part)
        val assembled = result.assembled
        // The persistent assembler returns the assembled message only on
        // the inserted path; a replay (including one outliving its
        // bounded marker) comes back DUPLICATE with no message.
        val completed = assembled.takeIf {
            result.outcome == PartOutcome.ACCEPTED
        }
        val rowInserted = completed != null
        var contactOutcome: SenderContactOutcome? = null
        var alertAllowed = false
        var alertPosted = false
        if (completed != null) {
            contactOutcome = try {
                contactLookup(completed.key.sender)
            } catch (_: RuntimeException) {
                SenderContactOutcome.LOOKUP_FAILED
            }
            alertAllowed = decideInboundAlert(alertMode, contactOutcome)
            if (alertAllowed) {
                alertPosted = try {
                    notify(completed)
                } catch (_: RuntimeException) {
                    false
                }
            }
        }
        return CarrierInboundResult(
            outcome = result.outcome,
            assembled = completed,
            rowInserted = rowInserted,
            alertPosted = alertPosted,
            alertAllowed = alertAllowed,
            contactOutcome = contactOutcome,
            unreadCount = store.unread(part.subscriptionId).size,
        )
    }

    /**
     * Role loss: delegates to the assembler, which discards pending parts
     * (durably, when a journal is present) and keeps stored rows.
     * Returns false when durable pending cleanup could not complete and
     * will be retried on the next submission.
     */
    @Synchronized
    fun roleLost(): Boolean = assembler.roleLost()

    /** Stored unread rows, optionally scoped to one subscription. */
    fun unreadCount(subscriptionId: Int? = null): Int = store.unread(subscriptionId).size
}
