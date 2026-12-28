package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.seam.ProviderMessagesSeam
import org.evensteven.phone.ui.seam.SipAccountSeam

/** voip.ms 3CX sending token for a voip.ms line: store/clear only, never displayed (#738 D1). */
@Composable
internal fun VoipMsTokenRow(account: SipAccount, sipAccounts: SipAccountSeam, providerMessages: ProviderMessagesSeam) {
    if (!isVoipMs(account.domain)) return
    var storedToken by remember(account.id) {
        mutableStateOf(sipAccounts.voipMsToken(account.id))
    }
    var tokenInput by remember(account.id) { mutableStateOf("") }
    var showToken by remember(account.id) { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .testTag("voipms_token_row"),
    ) {
        Text(stringResource(R.string.voipms_token_title), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(if (voipMsTokenIsSet(storedToken)) R.string.voipms_token_on else R.string.voipms_token_off),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!voipMsTokenIsSet(storedToken)) {
            Text(
                stringResource(R.string.voipms_token_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = tokenInput,
            onValueChange = { tokenInput = it },
            label = { Text(stringResource(R.string.voipms_token_field)) },
            singleLine = true,
            visualTransformation = voipMsTokenVisualTransformation(showToken),
            trailingIcon = {
                IconButton(
                    onClick = { showToken = !showToken },
                    modifier = Modifier.testTag("voipms_token_reveal"),
                ) {
                    Icon(
                        imageVector = if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = stringResource(if (showToken) R.string.hide_password else R.string.show_password),
                    )
                }
            },
            modifier = Modifier.fillMaxWidth().testTag("voipms_token_input"),
        )
        Row {
            TextButton(
                enabled = canSaveVoipMsToken(tokenInput),
                onClick = {
                    val trimmed = tokenInput.trim()
                    sipAccounts.setVoipMsToken(account.id, trimmed)
                    providerMessages.sourceChanged(account.id)
                    storedToken = trimmed
                    tokenInput = ""
                },
                modifier = Modifier.testTag("voipms_token_save"),
            ) { Text(stringResource(R.string.save)) }
            if (voipMsTokenIsSet(storedToken)) {
                TextButton(
                    onClick = {
                        sipAccounts.setVoipMsToken(account.id, null)
                        storedToken = null
                        tokenInput = ""
                        providerMessages.invalidatePort(account.id)
                        providerMessages.sourceChanged(account.id)
                    },
                    modifier = Modifier.testTag("voipms_token_remove"),
                ) { Text(stringResource(R.string.remove)) }
            }
        }
    }
}

/** Masked by default, reveal toggle follows the password-field precedent (show/hide affordance). */
internal fun voipMsTokenVisualTransformation(showToken: Boolean): VisualTransformation =
    if (showToken) VisualTransformation.None else PasswordVisualTransformation()

/** True when a non-blank token may be saved (whitespace-only is refused). */
internal fun canSaveVoipMsToken(input: String): Boolean = input.trim().isNotEmpty()

/** True when a stored token exists for the line (value itself is never displayed). */
internal fun voipMsTokenIsSet(storedToken: String?): Boolean = storedToken != null
