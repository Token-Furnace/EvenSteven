package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus

/** What the sync needs from the app's message storage, for one line. */
interface ProviderMessageStore {
    fun cursor(): String
    fun saveCursor(cursor: String)

    /** True once the history that existed before this line was connected has been read to its end. */
    fun historyDone(): Boolean
    fun markHistoryDone()

    /** False when the message is already stored. Must not touch a stored message (its read state stays). */
    fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean
    fun status(clientRef: String): VoipMessageStatus?
    fun setStatus(clientRef: String, status: VoipMessageStatus)

    /** A status with the carrier's [reason] (may be empty) to show beside it. */
    fun setStatus(clientRef: String, status: VoipMessageStatus, reason: String) = setStatus(clientRef, status)

    /** Messages handed to [ProviderMessagePort.send] without an answer yet. */
    fun unanswered(): List<ProviderOutgoing>

    /** Attachments known but not stored yet. */
    fun missingMedia(): List<ProviderMediaRef>
    fun saveMedia(ref: String, bytes: ByteArray)
}

/**
 * One pass over one line: send what had no answer, take new messages and
 * statuses, fetch missing pictures. Callers must not run two passes of the
 * same line at once. Safe to stop anywhere: the cursor is saved only after
 * its page is stored, and stored messages are recognised by id.
 */
class ProviderMessageSync(
    private val port: ProviderMessagePort,
    private val store: ProviderMessageStore,
) {
    data class Result(val added: List<ProviderIncoming>, val unavailable: String? = null)

    fun run(): Result {
        store.unanswered().forEach(::deliver)
        val added = mutableListOf<ProviderIncoming>()
        // Not "the cursor is empty": the first sync may be interrupted, and its later pages are history too.
        val firstSync = !store.historyDone()
        for (round in 0 until MAX_PAGES) {
            val before = store.cursor()
            val page = when (val answer = port.fetch(before)) {
                is ProviderFetch.Unavailable -> return Result(added, answer.reason)
                is ProviderFetch.Page -> answer
            }
            page.incoming.forEach { if (store.addIncoming(it, firstSync) && !firstSync) added += it }
            page.statuses.forEach { apply(it.clientRef, it.status, it.reason) }
            if (page.cursor.isNotEmpty()) store.saveCursor(page.cursor)
            if (!page.more || page.cursor == before) {
                if (firstSync) store.markHistoryDone()
                break
            }
        }
        fetchMedia()
        return Result(added)
    }

    /** Pictures not stored yet; also the action behind "tap to retry". Returns how many are still missing. */
    fun fetchMedia(): Int = store.missingMedia().count { wanted ->
        val bytes = port.media(wanted.ref)
        if (bytes != null && bytes.isNotEmpty()) store.saveMedia(wanted.ref, bytes)
        bytes == null || bytes.isEmpty()
    }

    fun deliver(message: ProviderOutgoing) {
        when (val outcome = port.send(message)) {
            is ProviderSendOutcome.Answered -> apply(message.clientRef, outcome.status, outcome.reason)
            ProviderSendOutcome.NoAnswer ->
                if (port.retriesNoAnswer) Unit // stays SENDING; the next pass repeats it with the same reference
                else apply(message.clientRef, ProviderStatus.UNKNOWN) // may have been sent; never retried, user resend only
        }
    }

    private fun apply(clientRef: String, status: ProviderStatus, reason: String = "") {
        val current = store.status(clientRef) ?: return
        val next = when (status) {
            ProviderStatus.PENDING -> return
            ProviderStatus.ACCEPTED -> VoipMessageStatus.SENT
            ProviderStatus.DELIVERED -> VoipMessageStatus.DELIVERED
            ProviderStatus.REFUSED -> VoipMessageStatus.FAILED
            ProviderStatus.UNKNOWN -> VoipMessageStatus.UNKNOWN
        }
        if (next == current) return
        // Stale/out-of-order reports never regress a settled state (J4b):
        // a proven delivery or an explicit failure is final here — an
        // explicit user retry re-enters SENDING through the service,
        // outside this mapping — and an ambiguous UNKNOWN never overwrites
        // a proven acceptance. UNKNOWN accepting a later ACCEPTED/DELIVERED
        // report stays allowed: that is reconciliation, not regression.
        // Only a handset receipt corrects a failure: the carrier can call a
        // message undelivered and still deliver it later.
        if (current == VoipMessageStatus.DELIVERED) return
        if (current == VoipMessageStatus.FAILED && next != VoipMessageStatus.DELIVERED) return
        // With a reason it is not ambiguous: the carrier says it is not delivered (yet).
        if (next == VoipMessageStatus.UNKNOWN && current == VoipMessageStatus.SENT && reason.isEmpty()) return
        if (reason.isEmpty()) store.setStatus(clientRef, next) else store.setStatus(clientRef, next, reason)
    }

    private companion object {
        const val MAX_PAGES = 20
    }
}
