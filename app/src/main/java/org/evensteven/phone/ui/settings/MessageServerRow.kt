package org.evensteven.phone.ui.settings

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.messaging.MessageRelayConfig
import org.evensteven.phone.messaging.RelayMessagePort
import org.evensteven.phone.messaging.RelayPairingOffer
import org.evensteven.phone.model.AudioOnlyProviderPolicy
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam
import org.evensteven.phone.ui.seam.ProviderMessagesSeam
import org.evensteven.phone.ui.seam.SeamRelayConfig
import org.evensteven.phone.ui.seam.SipAccountSeam
import java.net.URI

/** Pictures and long texts of a voip.ms line: pair it with the owner's message server, or switch that off (#42). */
@Composable
internal fun MessageServerRow(
    account: SipAccount,
    eventsSink: EvenStevenEventSinkSeam,
    sipAccounts: SipAccountSeam,
    providerMessages: ProviderMessagesSeam,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var relay by remember(account.id) { mutableStateOf(sipAccounts.messageRelay(account.id)) }
    var offer by remember(account.id) { mutableStateOf<RelayPairingOffer?>(null) }
    var pairing by remember(account.id) { mutableStateOf(false) }
    if (relay == null && !isVoipMs(account.domain)) return

    fun say(text: Int) {
        val message = context.getString(text)
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        eventsSink.text(kind = "toast", text = message)
    }
    fun read(text: String?) {
        offer = RelayPairingOffer.parse(text.orEmpty())
        if (offer == null) say(R.string.msgserver_bad)
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result -> result.contents?.let(::read) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("msgserver_row")) {
        Text(stringResource(R.string.msgserver_title), style = MaterialTheme.typography.titleSmall)
        val host = relay?.let { runCatching { URI(it.url).host }.getOrNull() }
        Text(
            if (relay == null) stringResource(R.string.msgserver_off) else stringResource(R.string.msgserver_on, host.orEmpty()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (relay == null) {
            Text(
                stringResource(R.string.msgserver_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row {
            if (relay == null) {
                TextButton(
                    enabled = !pairing,
                    onClick = {
                        scanner.launch(
                            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false)
                                .setOrientationLocked(false).setPrompt(""),
                        )
                    },
                ) { Text(stringResource(R.string.msgserver_scan)) }
                TextButton(
                    enabled = !pairing,
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        read(clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString())
                    },
                ) { Text(stringResource(R.string.msgserver_paste)) }
            } else {
                TextButton(onClick = {
                    relay?.let { old -> scope.launch(Dispatchers.IO) { RelayMessagePort(MessageRelayConfig(old.url, old.token, old.certSha256)).wakeAt("") } }
                    sipAccounts.setMessageRelay(account.id, null)
                    // Like pairing: a source change, so revision-watchers
                    // (the mailbox off-warning) refresh at once (review D2).
                    providerMessages.sourceChanged(account.id)
                    providerMessages.invalidatePort(account.id)
                    relay = null
                }) { Text(stringResource(R.string.remove)) }
            }
        }
    }

    offer?.let { scanned ->
        AlertDialog(
            onDismissRequest = { offer = null },
            title = { Text(stringResource(R.string.msgserver_title)) },
            text = { Text(stringResource(R.string.msgserver_confirm, scanned.number, scanned.host)) },
            dismissButton = { TextButton(onClick = { offer = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    offer = null
                    pairing = true
                    scope.launch {
                        val paired = withContext(Dispatchers.IO) { RelayMessagePort.pair(scanned) }
                        if (paired == null) {
                            say(R.string.msgserver_failed)
                        } else {
                            sipAccounts.setMessageRelay(account.id, SeamRelayConfig(paired.url, paired.token, paired.certSha256, isUsable = true))
                            providerMessages.sourceChanged(account.id)
                            providerMessages.invalidatePort(account.id)
                            relay = SeamRelayConfig(paired.url, paired.token, paired.certSha256, isUsable = true)
                        }
                        pairing = false
                    }
                }) { Text(stringResource(R.string.confirm)) }
            },
        )
    }
}

/**
 * Same voip.ms classification as the rest of the app (`AudioOnlyProviderPolicy.
 * isAudioOnlyProviderDomain`): stored domains may carry scheme/port/path
 * (e.g. `sip://atlanta1.voip.ms:5060`), which must still show the row.
 */
internal fun isVoipMs(domain: String): Boolean =
    org.evensteven.phone.model.AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(domain)
