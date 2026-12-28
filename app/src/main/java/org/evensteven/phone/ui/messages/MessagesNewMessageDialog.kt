package org.evensteven.phone.ui.messages

import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.annotation.StringRes
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R

/**
 * #1143: the new-message window must not say "SIP" only when a SIM line can be
 * chosen: mixed/SIM windows use neutral wording, SIP-only keeps the SIP words.
 */
data class NewMessageWindowWording(
    @StringRes val titleRes: Int,
    @StringRes val fromAccountRes: Int
)

/** SIP-only keeps the SIP wording; any choosable SIM line switches to neutral words. */
fun newMessageWindowWording(simLineChoosable: Boolean): NewMessageWindowWording =
    if (simLineChoosable) {
        NewMessageWindowWording(R.string.messages_new_any_line, R.string.messages_from_any_line)
    } else {
        NewMessageWindowWording(R.string.messages_new, R.string.messages_from_account)
    }

/** A SIM line among the choosable options (ids are "carrier:<subscription>"). */
fun simLineChoosable(options: List<AccountOptionUi>): Boolean =
    options.any { it.id.startsWith("carrier:") }

/**
 * New-message dialog rendering. Takes the pure [NewMessageUiState] (with its
 * registration already resolved by the wiring layer), enabled-account options,
 * and a pre-resolved [offlineWarningText]; emits events back to the wiring layer.
 */
@Composable
fun NewMessageDialogUi(
    state: NewMessageUiState,
    accountOptions: List<AccountOptionUi>,
    offlineWarningText: String?,
    onEvent: (NewMessageUiEvent) -> Unit,
    onSendClick: () -> Unit,
    onDismiss: () -> Unit,
    belowError: @Composable () -> Unit = {},
    /** Whether the chosen line can carry a picture at all (#1106): a SIM, or a SIP line with a provider. */
    showAddPicture: Boolean = false,
    onAddPicture: () -> Unit = {},
    onRemovePicture: () -> Unit = {},
    gifStillNotice: String? = null,
    videoTooLargeNotice: String? = null,
    /** #1143 recovery picker (SIM lines offered beside the options row) also makes a SIM choosable. */
    simRecoveryPickerOffered: Boolean = false,
    /** Saved name of the typed recipient (#1489); the field keeps what was typed. */
    targetContactName: String? = null
) {
    val wording = newMessageWindowWording(
        simLineChoosable = simLineChoosable(accountOptions) || simRecoveryPickerOffered
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(wording.titleRes)) },
        text = {
            // #963: scroll, so a short (landscape) window never squeezes the Message field.
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // A started draft stays visible with its reason when its last line is gone (#41).
                if (accountOptions.isEmpty() && !state.draftStarted) {
                    Text(
                        text = stringResource(R.string.messages_no_sip_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    Text(
                        text = stringResource(wording.fromAccountRes),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        accountOptions.forEach { option ->
                            val dot = registrationKindColor(
                                option.registrationKind,
                                MaterialTheme.colorScheme.error,
                                MaterialTheme.colorScheme.outline
                            )
                            FilterChip(
                                modifier = Modifier.testTag("messages_new_line_option"),
                                selected = option.isSelected,
                                onClick = {
                                    onEvent(
                                        NewMessageUiEvent.AccountSelected(
                                            accountId = option.id,
                                            registrationKind = option.registrationKind
                                        )
                                    )
                                },
                                leadingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(dot)
                                    )
                                },
                                label = { Text(option.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                        }
                    }

                    OutlinedTextField(
                        value = state.target,
                        onValueChange = { onEvent(NewMessageUiEvent.TargetChanged(it)) },
                        label = { Text(stringResource(R.string.messages_to_hint)) },
                        supportingText = targetContactName?.let { name -> { Text(name) } },
                        singleLine = true,
                        enabled = !state.sending,
                        modifier = Modifier.fillMaxWidth().testTag("messages_new_target")
                    )

                    OutlinedTextField(
                        value = state.body,
                        onValueChange = { onEvent(NewMessageUiEvent.BodyChanged(it)) },
                        label = { Text(stringResource(R.string.messages_input_hint)) },
                        minLines = 2,
                        maxLines = 4,
                        enabled = !state.sending,
                        modifier = Modifier.fillMaxWidth().testTag("messages_new_body")
                    )

                    state.attachedPicture?.let { uri ->
                        AttachedPicture(uri, removable = !state.sending, onRemove = onRemovePicture)
                    }

                    gifStillNotice?.let { notice ->
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("messages_new_mms_gif_still_notice")
                        )
                    }

                    videoTooLargeNotice?.let { notice ->
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("messages_new_mms_video_too_large_notice")
                        )
                    }

                    if (showAddPicture) {
                        TextButton(
                            onClick = onAddPicture,
                            enabled = !state.sending,
                            modifier = Modifier.testTag("messages_new_add_picture")
                        ) { Text(stringResource(R.string.messages_mms_add_picture)) }
                    }

                    if (state.showTooManyPictureRecipientsWarning) {
                        Text(
                            text = stringResource(R.string.messages_new_picture_too_many_recipients),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("messages_new_picture_too_many_recipients")
                        )
                    }

                    if (offlineWarningText != null) {
                        Text(
                            text = offlineWarningText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    state.visibleErrorText?.let { error ->
                        Text(
                            text = error,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    belowError()
                }
            }
        },
        confirmButton = {
            Button(enabled = state.canSend, onClick = onSendClick, modifier = Modifier.testTag("messages_new_send")) {
                Text(stringResource(R.string.messages_send))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
