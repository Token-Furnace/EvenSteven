package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus

/** What the sync needs from the app's message storage, for one line. */
interface ProviderMessageStore {
    fun cursor(): String
    fun saveCursor(cursor: String)

    /** True once the history that existed before this line was connected has been read to its end. */
    fun historyDone(): Boolean
    fun markHistoryDone()

    /** True when a message with this id is stored. */
    fun hasIncoming(providerId: String): Boolean = false

    /** False when the message is already stored. Must not touch a stored message (its read state stays). */
    fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean

    /**
     * A new message was stored. Called at once, before the rest of the pass: from here on the text's
     * other copy is dropped, so if the pass ended first nobody would ever hear of it.
     */
    fun announce(message: ProviderIncoming)

    /** The source passed over a message for another phone number; the user must be able to see that. */
    fun otherNumberSeen() = Unit
    fun status(clientRef: String): VoipMessageStatus?
    /** [errorDetail] is the provider's own words verbatim when it refused; blank keeps the stored words. */
    fun setStatus(clientRef: String, status: VoipMessageStatus, errorDetail: String = "")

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
    private val attemptLog: SendAttemptLog? = null,
) {
    data class Result(val added: List<ProviderIncoming>, val unavailable: String? = null)

    fun run(): Result {
        // A source that only receives would refuse them, also those that the line's sending source still repeats.
        if (port.canSend) store.unanswered().forEach { deliver(it) }
        val added = mutableListOf<ProviderIncoming>()
        // Not "the cursor is empty": the first sync may be interrupted, and its later pages are history too.
        val firstSync = !store.historyDone()
        for (round in 0 until MAX_PAGES) {
            val before = store.cursor()
            val page = when (val answer = port.fetch(before)) {
                is ProviderFetch.Unavailable -> return Result(added, answer.reason)
                is ProviderFetch.Page -> answer
            }
            for (message in page.incoming) {
                if (store.hasIncoming(ProviderMessageIds.atOtherSource(message.providerId))) continue
                if (store.addIncoming(message, firstSync) && !firstSync) {
                    added += message
                    store.announce(message)
                }
            }
            page.statuses.forEach { apply(it.clientRef, it.status, it.reason) }
            if (page.otherNumber) store.otherNumberSeen()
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

    /** [handOver] is called right before the port is asked: from then on the message may have left. */
    fun deliver(message: ProviderOutgoing, handOver: () -> Unit = {}) {
        // An earlier attempt may already have left (or may have). Asked
        // whatever the port is now: the line may have got another route
        // since (a token after a relay-only attempt, #948), and repeating
        // the attempt there could send the text twice. The one safe repeat
        // is the same kind of route the mark came from: a retry-safe route
        // dedupes by clientRef, so another pass there repeats with the
        // same reference. Every other marked attempt becomes UNKNOWN here
        // and is not sent again by itself.
        if (attemptLog?.started(message.clientRef) == true) {
            val sameRetrySafeRoute = port.retriesNoAnswer &&
                attemptLog.startedOnRetrySafeRoute(message.clientRef)
            if (!sameRetrySafeRoute) {
                handOver()
                apply(message.clientRef, ProviderStatus.UNKNOWN)
                attemptLog.finished(message.clientRef)
                return
            }
        }
        // The mark comes before the hand-over, on every route: if it cannot
        // be stored, nothing left the phone. A no-answer repeat on a
        // retry-safe route keeps its mark (below), so a later route change
        // still finds it.
        attemptLog?.markStarted(message.clientRef, port.retriesNoAnswer)
        handOver()
        val answer = try {
            port.send(message)
        } catch (_: Exception) {
            // The request may have left before the port broke: not confirmed, and never repeated from here.
            apply(message.clientRef, ProviderStatus.UNKNOWN, ProviderSendAttempts.SEND_ERROR)
            attemptLog?.finished(message.clientRef)
            return
        }
        when (val outcome = answer) {
            is ProviderSendOutcome.Answered -> {
                apply(message.clientRef, outcome.status, outcome.reason)
                attemptLog?.finished(message.clientRef)
            }
            ProviderSendOutcome.NoAnswer ->
                if (port.retriesNoAnswer) Unit // stays SENDING and keeps its mark; the next pass on this route repeats it with the same reference
                else {
                    // May have been sent; never retried, user resend only.
                    apply(message.clientRef, ProviderStatus.UNKNOWN)
                    attemptLog?.finished(message.clientRef)
                }
        }
    }

    private fun apply(clientRef: String, status: ProviderStatus, reason: String = "") {
        val current = store.status(clientRef) ?: return
        val next = when (status) {
            ProviderStatus.PENDING -> return
            ProviderStatus.ACCEPTED -> VoipMessageStatus.SENT
            ProviderStatus.DELIVERED -> VoipMessageStatus.DELIVERED
            // The provider refused this message: Rejected, with its own words when it gave them.
            ProviderStatus.REFUSED -> VoipMessageStatus.REJECTED
            ProviderStatus.UNKNOWN -> VoipMessageStatus.UNKNOWN
        }
        // A wordless refusal first, the provider's words later: keep them.
        if (next == current) {
            if (next == VoipMessageStatus.REJECTED && reason.isNotBlank()) store.setStatus(clientRef, next, reason)
            return
        }
        // Stale/out-of-order reports never regress a settled state (J4b):
        // a proven delivery or an explicit failure is final here — an
        // explicit user retry re-enters SENDING through the service,
        // outside this mapping — and an ambiguous UNKNOWN never overwrites
        // a proven acceptance. UNKNOWN accepting a later ACCEPTED/DELIVERED
        // report stays allowed: that is reconciliation, not regression.
        // Only a handset receipt corrects a failure: the carrier can call a
        // message undelivered and still deliver it later.
        if (current == VoipMessageStatus.DELIVERED) return
        if (current == VoipMessageStatus.FAILED && next != VoipMessageStatus.DELIVERED
            && next != VoipMessageStatus.REJECTED) return
        // An explicit refusal is final like an explicit failure: a later report
        // must not resurrect the message outside a user retry (J4b).
        if (current == VoipMessageStatus.REJECTED && next != VoipMessageStatus.DELIVERED) return
        // With the carrier's words it is not ambiguous: not delivered (yet). No
        // words, or only our own broken-off send, never undoes an acceptance.
        val carrierSays = reason.isNotEmpty() && reason != ProviderSendAttempts.SEND_ERROR
        if (next == VoipMessageStatus.UNKNOWN && current == VoipMessageStatus.SENT && !carrierSays) return
        store.setStatus(clientRef, next, reason)
    }

    private companion object {
        const val MAX_PAGES = 20
    }
}

/**
 * The detail to store with [status]: a refusal without words keeps the words already [stored] for this try.
 * Our own markers are not the provider's words. A resend goes through SENDING, which clears them.
 */
fun detailToStore(status: VoipMessageStatus, detail: String, stored: String): String {
    val ownMarker = stored == ProviderSendAttempts.SEND_ERROR ||
        stored == ProviderSendAttempts.NO_SOURCE ||
        stored == ProviderSendAttempts.PICTURE_NOT_READY ||
        stored == ProviderSendAttempts.RELAY_REFUSED ||
        stored == ProviderSendAttempts.RELAY_AUTH_REFUSED
    val keep = status == VoipMessageStatus.REJECTED && detail.isBlank() && !ownMarker
    return if (keep) stored else detail
}
