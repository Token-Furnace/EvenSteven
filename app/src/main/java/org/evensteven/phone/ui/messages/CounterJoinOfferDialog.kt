package org.evensteven.phone.ui.messages

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import org.evensteven.counterjoin.Analysis
import org.evensteven.counterjoin.CounterJoinOfferState
import org.evensteven.counterjoin.CounterJoinOfferState.OfferDecision
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.messaging.VoipMessageSendResult

/** Sends the chosen text; the second argument must be called with the outcome. */
internal typealias CounterJoinSend = (chosen: String, settled: (VoipMessageSendResult) -> Unit) -> Unit

private class PendingOffer(val key: String, val offer: Analysis, val original: String, val send: (String) -> Unit)

/** The text comes back to the composer, so it is still the same message. */
internal fun VoipMessageSendResult.returnsText(): Boolean =
    this is VoipMessageSendResult.Failed && !mayHaveLeft && !storedInThread

/**
 * #747: asks once per message, before a text leaves, whether plain characters may replace
 * curly quotes and long dashes when that saves pieces. The returned function
 * calls `send` with the text to send, at once when there is nothing to ask.
 * Dismissing the dialog sends nothing and keeps the draft; sending that draft
 * again sends it as written, without a second question.
 */
@Composable
internal fun rememberCounterJoinOffer(
    app: EvenStevenApp
): (accountId: String, target: String, text: String, send: CounterJoinSend) -> Unit {
    val asked = app.callCoordinator.counterJoinOfferState
    var pending by remember { mutableStateOf<PendingOffer?>(null) }
    pending?.let { ask ->
        fun answer(text: String) {
            pending = null
            ask.send(text)
        }
        DisposableEffect(ask) {
            // The screen went away (rotation) with the question open: it may be asked again.
            onDispose { if (pending === ask) asked.forget(ask.key) }
        }
        AlertDialog(
            onDismissRequest = { pending = null },
            modifier = Modifier.testTag("counterjoin_offer_dialog"),
            title = { Text(stringResource(R.string.counterjoin_offer_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.counterjoin_offer_sends_as,
                        ask.offer.sendsAsNPieces ?: 0,
                        ask.offer.insteadOfMPieces
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        asked.chooseOriginal(ask.key)
                        answer(ask.original)
                    },
                    modifier = Modifier.testTag("counterjoin_offer_original")
                ) { Text(stringResource(R.string.counterjoin_offer_original)) }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        asked.chooseReplacement(ask.key)
                        answer(ask.offer.replacement ?: ask.original)
                    },
                    modifier = Modifier.testTag("counterjoin_offer_replacement")
                ) { Text(stringResource(R.string.counterjoin_offer_replacement)) }
            }
        )
    }
    return { accountId, target, text, send ->
        val offer = app.callCoordinator.counterJoinOffer(accountId, target, text)
        val key = CounterJoinOfferState.messageKey(accountId, target, text)
        val leave: (String) -> Unit = { chosen ->
            send(chosen) { result -> if (!result.returnsText()) asked.forget(key) }
        }
        when (asked.decide(key, offer?.sendsAsNPieces, offer?.insteadOfMPieces ?: 0)) {
            is OfferDecision.Offer -> pending = PendingOffer(key, checkNotNull(offer), text, leave)
            OfferDecision.ChosenReplacement -> leave(offer?.replacement ?: text)
            OfferDecision.ChosenOriginal, OfferDecision.NoOffer -> leave(text)
        }
    }
}
