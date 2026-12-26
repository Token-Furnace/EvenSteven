package org.evensteven.phone.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.messaging.NanpNumber
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.seam.ProviderMessagesSeam
import org.evensteven.phone.ui.seam.SipAccountSeam

/**
 * The voip.ms 3CX direct-port sending number (DID) of one line (#738 D3).
 *
 * The sending address must come from a ten-digit North American number, never
 * from the SIP username. Unset stays empty (and the direct port is unusable)
 * rather than falling back to [SipAccount.username].
 */
@Composable
internal fun VoipMsDidRow(account: SipAccount, sipAccounts: SipAccountSeam, providerMessages: ProviderMessagesSeam) {
    if (!isVoipMs(account.domain)) return
    val context = LocalContext.current
    var did by remember(account.id) { mutableStateOf(sipAccounts.getVoipMsDid(account.id)) }
    var field by remember(account.id) { mutableStateOf("") }

    fun clearDid() {
        sipAccounts.setVoipMsDid(account.id, null)
        did = ""
        field = ""
        providerMessages.invalidatePort(account.id)
        providerMessages.sourceChanged(account.id)
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("voipms_did_row")) {
        Text(stringResource(R.string.voipms_did_title), style = MaterialTheme.typography.titleSmall)
        Text(
            if (did.isBlank()) {
                stringResource(R.string.voipms_did_not_set)
            } else {
                stringResource(R.string.voipms_did_set, did)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (did.isBlank()) {
            Text(
                stringResource(R.string.voipms_did_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = field,
            onValueChange = { field = it },
            label = { Text(stringResource(R.string.voipms_did_field)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("voipms_did_input"),
        )
        Row {
            TextButton(
                onClick = {
                    when (val action = voipMsDidSaveAction(field)) {
                        VoipMsDidSaveAction.Clear -> clearDid()
                        VoipMsDidSaveAction.Refuse ->
                            Toast.makeText(context, R.string.voipms_did_invalid, Toast.LENGTH_LONG).show()
                        is VoipMsDidSaveAction.Save -> {
                            sipAccounts.setVoipMsDid(account.id, action.did)
                            did = action.did
                            field = action.did
                            providerMessages.sourceChanged(account.id)
                        }
                    }
                },
                modifier = Modifier.testTag("voipms_did_save"),
            ) { Text(stringResource(R.string.save)) }
            TextButton(
                onClick = { clearDid() },
                modifier = Modifier.testTag("voipms_did_clear"),
            ) { Text(stringResource(R.string.remove)) }
        }
    }
}

/** What the save button does with the field text: clear, refuse with a Toast, or save normalized digits. */
internal sealed interface VoipMsDidSaveAction {
    data object Clear : VoipMsDidSaveAction
    data object Refuse : VoipMsDidSaveAction
    data class Save(val did: String) : VoipMsDidSaveAction
}

/**
 * Pure save gate for [VoipMsDidRow]: blank clears, a ten-digit North American
 * number (normalized by [NanpNumber.digits]) saves, anything else is refused.
 */
internal fun voipMsDidSaveAction(field: String): VoipMsDidSaveAction {
    if (field.isBlank()) return VoipMsDidSaveAction.Clear
    val digits = NanpNumber.digits(field) ?: return VoipMsDidSaveAction.Refuse
    return VoipMsDidSaveAction.Save(digits)
}
