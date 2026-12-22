package org.evensteven.phone.ui.messages

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import org.evensteven.counterjoin.Analysis
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R

private class PendingOffer(val offer: Analysis, val original: String, val send: (String) -> Unit)

/**
 * #747: asks once, before a text leaves, whether plain characters may replace
 * curly quotes and long dashes when that saves pieces. The returned function
 * calls `send` with the text to send, at once when there is nothing to ask.
 * Dismissing the dialog sends nothing and keeps the draft.
 */
@Composable
internal fun rememberCounterJoinOffer(
    app: EvenStevenApp
): (accountId: String, target: String, text: String, send: (String) -> Unit) -> Unit {
    var pending by remember { mutableStateOf<PendingOffer?>(null) }
    pending?.let { ask ->
        fun answer(text: String) {
            pending = null
            ask.send(text)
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
                    onClick = { answer(ask.original) },
                    modifier = Modifier.testTag("counterjoin_offer_original")
                ) { Text(stringResource(R.string.counterjoin_offer_original)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { answer(ask.offer.replacement ?: ask.original) },
                    modifier = Modifier.testTag("counterjoin_offer_replacement")
                ) { Text(stringResource(R.string.counterjoin_offer_replacement)) }
            }
        )
    }
    return { accountId, target, text, send ->
        val offer = app.callCoordinator.counterJoinOffer(accountId, target, text)
        if (offer == null) send(text) else pending = PendingOffer(offer, text, send)
    }
}
