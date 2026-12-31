package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What one carrier read attempt decided to publish for the full read
 * (#1509 four states).
 *
 * The holder's fail-closed gates (SMS role + texts consent) run inside every
 * read, so a late result that lost role or consent mid-flight already came
 * back discarded; this layer only decides publish timing.
 */
internal sealed class CarrierReadAttemptDecision {
    /** Nothing more may land (generation superseded, or the failure stays behind the time limit). */
    object Discarded : CarrierReadAttemptDecision()

    /** The full read may land as rendered (success or fail-closed empty). */
    data class Full(
        val conversations: List<VoipConversation>,
        val blocked: List<VoipMessage>,
        val succeededEmpty: Boolean,
    ) : CarrierReadAttemptDecision()

    /** The full read failed outright; the failure card may land. */
    data class Failed(val failure: CarrierReadFailure) : CarrierReadAttemptDecision()

    /** Access-off reads as an empty cursor: never state2, never a wiped list. */
    object AccessOff : CarrierReadAttemptDecision()
}

/**
 * Applies one attempt's decision to the Messages read state. A full success —
 * early or late — clears the failure card so the list (or the genuine empty
 * state) replaces "Loading took too long" exactly when the read settles.
 */
internal fun applyCarrierReadDecision(
    decision: CarrierReadAttemptDecision,
    setConversations: (List<VoipConversation>) -> Unit,
    setBlocked: (List<VoipMessage>) -> Unit,
    setSucceededEmpty: (Boolean) -> Unit,
    setFailed: (CarrierReadFailure?) -> Unit,
) {
    when (decision) {
        is CarrierReadAttemptDecision.Full -> {
            setConversations(decision.conversations)
            setBlocked(decision.blocked)
            setSucceededEmpty(decision.succeededEmpty)
            setFailed(null)
        }
        is CarrierReadAttemptDecision.Failed -> {
            setFailed(decision.failure)
            setSucceededEmpty(false)
        }
        is CarrierReadAttemptDecision.AccessOff -> {
            // access off reads as an empty cursor: never state2, never a wiped list
            setFailed(CarrierReadFailure.AccessOff)
            setSucceededEmpty(false)
        }
        is CarrierReadAttemptDecision.Discarded -> {}
    }
}

/**
 * #1509/#1514 one carrier read attempt: quick thread-list-first read, then the
 * full read, under [timeLimitMs]. The time limit shows state4 ("Loading took
 * too long") while the read keeps running; a read that finishes late still
 * replaces that card with its list (#1509 comment 8133305474: keep the read
 * running; if it finishes, show the list). A retry supersedes the generation:
 * [currentGen] moving on discards this attempt's late completions. Role or
 * consent lost mid-read already emptied the holder's result; publishing it is
 * the discard working, never stale rows. A late failure stays behind the
 * time-limit card already shown instead of overwriting it.
 *
 * Quick thread-list-first rows are handed to [onQuickRows] as soon as they
 * settle (before the full read), exactly like the screen they feed.
 */
internal suspend fun runCarrierReadAttempt(
    gen: Int,
    currentGen: () -> Int,
    timedOutNow: () -> Boolean,
    loadingNow: () -> Boolean,
    applyTimeout: (timedOut: Boolean, loading: Boolean, failed: CarrierReadFailure?) -> Unit,
    quickRead: suspend () -> List<VoipConversation>,
    onQuickRows: (List<VoipConversation>) -> Unit,
    fullRead: suspend () -> Pair<List<VoipConversation>, List<VoipMessage>>,
    holderAvailable: () -> Boolean,
    accessOff: Boolean,
    timeLimitMs: Long,
): CarrierReadAttemptDecision = coroutineScope {
    val timer = launch {
        delay(timeLimitMs)
        if (loadingNow()) {
            applyTimeout(true, false, CarrierReadFailure.TimeLimit)
        }
    }
    // #1509 thread-list-first: render latest SMS threads before the full read.
    val quickOutcome = runCatching {
        withContext(Dispatchers.IO) {
            quickRead()
        }
    }
    if (gen == currentGen()) {
        quickOutcome.fold(
            onSuccess = { quickConvs -> onQuickRows(quickConvs) },
            onFailure = { e ->
                if (e is kotlinx.coroutines.CancellationException && !timedOutNow()) throw e
            },
        )
    }
    val outcome = if (holderAvailable()) {
        runCatching {
            withContext(Dispatchers.IO) {
                fullRead()
            }
        }
    } else {
        null
    }
    val fullDecision: CarrierReadAttemptDecision? =
        if (gen == currentGen()) {
            outcome?.fold(
                onSuccess = { (convs, blocked) ->
                    if (accessOff) {
                        CarrierReadAttemptDecision.AccessOff
                    } else {
                        CarrierReadAttemptDecision.Full(
                            conversations = convs,
                            blocked = blocked,
                            succeededEmpty = convs.isEmpty() && blocked.isEmpty(),
                        )
                    }
                },
                onFailure = { e ->
                    if (e is kotlinx.coroutines.CancellationException && !timedOutNow()) throw e
                    if (timedOutNow()) {
                        // the time-limit card is already shown; a late failure
                        // must not overwrite it
                        null
                    } else {
                        val detail = when (e.message) {
                            "carrier_sms_null_cursor" -> CarrierReadFailure.NoReason
                            else -> CarrierReadFailure.AndroidError(
                                e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                            )
                        }
                        CarrierReadAttemptDecision.Failed(detail)
                    }
                },
            )
        } else {
            null
        }
    timer.cancel()
    fullDecision ?: CarrierReadAttemptDecision.Discarded
}

/**
 * What the list shows when the quick read settles.
 *
 * The quick read knows text messages only. It fills an empty screen fast
 * (#1509), but it must not replace a list already on screen: a conversation
 * with nothing but pictures is missing from it, so an open one closed, was
 * drawn again by the full read, was marked read again and so reloaded in a
 * loop. The full read, which follows at once, brings new and removes deleted
 * messages.
 *
 * With [textsReadable] false (texting role, consent or access gone) the quick
 * result is taken as it is, so the rows leave the screen at once.
 */
internal fun rowsAfterQuickRead(
    shown: List<VoipConversation>,
    quick: List<VoipConversation>,
    textsReadable: Boolean,
): List<VoipConversation> = if (shown.isEmpty() || !textsReadable) quick else shown
