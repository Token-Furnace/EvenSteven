package org.evensteven.phone.sms

import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.smsprovider.OutgoingSmsPart
import org.evensteven.smsprovider.OutgoingSmsPartState
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a settled carrier message may have reached the network, at least in
 * part. Android reports the outcome of each part of a concatenated message
 * (3GPP TS 23.040, 9.2.3.24.1) on its own, so one part with anything but a
 * definite refusal makes a verbatim resend a possible duplicate.
 */
fun carrierPartsMayHaveLeft(parts: List<OutgoingSmsPart>): Boolean =
    parts.any { it.state != OutgoingSmsPartState.FAILED && it.state != OutgoingSmsPartState.QUEUED }

/**
 * Runs one carrier send so that it always has an outcome. [attempt] calls its
 * argument right before the radio is asked: a throw before that is a definite
 * failure, a throw after it is not confirmed.
 */
inline fun carrierSendOutcome(
    log: (category: String) -> Unit = {},
    attempt: (handOver: () -> Unit) -> VoipMessageSendResult,
): VoipMessageSendResult {
    var mayHaveLeft = false
    return try {
        attempt { mayHaveLeft = true }
    } catch (e: Exception) {
        log(e.javaClass.simpleName)
        VoipMessageSendResult.Failed("carrier_send_error", mayHaveLeft = mayHaveLeft)
    }
}

/**
 * Failed rows whose retry was already taken, so a double press sends once.
 * Android gives the row id of a deleted newest row to the next one (SQLite
 * "INTEGER PRIMARY KEY" without AUTOINCREMENT), so a claim ends when a new row
 * gets its id: otherwise the retry of that new row would do nothing.
 */
class CarrierRetryClaims {
    private val taken: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** True for the first press only. */
    fun take(rowId: Long): Boolean = taken.add(rowId)

    /** A new text was just stored under [rowId]. */
    fun rowInserted(rowId: Long) {
        taken.remove(rowId)
    }
}

/** "Failed (no sms manager)": the outcome in the user's language, then the category. */
fun carrierFailureText(failure: VoipMessageSendResult.Failed, failed: String, notConfirmed: String): String {
    val label = if (failure.mayHaveLeft) notConfirmed else failed
    val category = failure.reason.removePrefix("carrier_send_").replace('_', ' ').trim()
    return if (category.isEmpty()) label else "$label ($category)"
}

/**
 * The compose screens' carrier send. The radio's answer can take a minute, so
 * [send] runs through [background] and its real outcome comes back through
 * [main]. [onResult] returns false when its screen is gone; a failure then
 * goes to [notify] instead, so it never passes unseen.
 */
fun sendCarrierText(
    background: (() -> Unit) -> Unit,
    main: (() -> Unit) -> Unit,
    failureText: (VoipMessageSendResult.Failed) -> String,
    notify: (String) -> Unit,
    onResult: (VoipMessageSendResult) -> Boolean,
    send: () -> VoipMessageSendResult,
) = background {
    // The support class settles its own errors; one that still escapes says nothing about the radio.
    val outcome = carrierSendOutcome { handOver ->
        handOver()
        send()
    }
    val result = if (outcome is VoipMessageSendResult.Failed) outcome.copy(reason = failureText(outcome)) else outcome
    main {
        if (!onResult(result) && result is VoipMessageSendResult.Failed) notify(result.reason)
    }
}
