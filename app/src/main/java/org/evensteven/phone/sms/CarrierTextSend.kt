package org.evensteven.phone.sms

import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.smsprovider.OutgoingSmsPart
import org.evensteven.smsprovider.OutgoingSmsPartState
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a carrier message is "not confirmed" rather than failed. Android
 * reports each part of a concatenated message (3GPP TS 23.040, 9.2.3.24.1) on
 * its own. One definitely refused part settles it: the reader cannot assemble
 * the text, so it failed and the user may retry by hand. Without a refusal,
 * any part that was handed over and has no answer may have arrived.
 */
fun carrierPartsMayHaveLeft(parts: List<OutgoingSmsPart>): Boolean =
    parts.none { it.state == OutgoingSmsPartState.FAILED } && parts.any { it.state != OutgoingSmsPartState.QUEUED }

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
    // #1103: the lost-role category in plain words, not the internal code
    // or its underscore-spaced echo.
    if (failure.reason == "sms_role_not_held") return "$label (EvenSteven is not the SMS app)"
    // The entry gate reports the same lost SMS role under its own category.
    if (failure.reason == "role_lost") return "$label (EvenSteven is not the SMS app)"
    // #1153: the lost phone role hides every SIM (unreadable phone-account
    // metadata), so the refusal names it and the fix instead of a generic
    // send failure.
    if (failure.reason == "phone_role_not_held") {
        return "$label (EvenSteven is not the default phone app, so it cannot see the SIM; set EvenSteven as default phone app)"
    }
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
