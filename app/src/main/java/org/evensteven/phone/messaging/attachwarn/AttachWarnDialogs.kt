package org.evensteven.phone.messaging.attachwarn

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R

/**
 * PROVIDER-REJECT slice D pre-send attachment tiers (#757 ADDENDUM + TIER CORRECTION).
 *
 * unreliable tier: popup with See the test results / Contact <provider> support / Send anyway
 * PRIMARY / Cancel, plus the optional per-type don't-warn-again checkbox. fails tier: abrupt
 * blocking dialog, copy-support PRIMARY, Send anyway / Cancel, no opt-out (NEVER
 * auto-suppressed). Every button is a TextButton over a string resource, so TalkBack reads it;
 * wording INTERIM: product-lead owns the exact text.
 */
data class AttachWarnDialogState(
    val row: AttachRow,
    val providerId: String,
    val providerLabel: String,
    val canonical: String,
    val sizeBytes: Long,
    val table: AttachResultsTable,
    val myNumber: String = "",
    val otherNumber: String = ""
)

@Composable
fun AttachWarnUnreliableDialog(
    state: AttachWarnDialogState,
    onSeeResults: () -> Unit,
    onCopySupport: (String) -> Unit,
    onSendAnyway: () -> Unit,
    onCancel: () -> Unit,
    onDontWarnChanged: (Boolean) -> Unit,
    dontWarn: Boolean
) {
    val body = stringResource(
        R.string.attachwarn_unreliable_body,
        state.providerLabel, state.row.attachmentType, state.row.lastTested ?: "unknown",
        state.row.arrived, state.row.attempts, state.row.statusesSeen.joinToString(", ")
    )
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.attachwarn_unreliable_title)) },
        text = {
            androidx.compose.foundation.layout.Column {
                Text(body)
                Row {
                    TextButton(
                        onClick = onSeeResults,
                        modifier = Modifier.testTag("attachwarn_unreliable_results")
                    ) { Text(stringResource(R.string.attachwarn_see_results)) }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = { onCopySupport(supportMessage(state)) },
                        modifier = Modifier.testTag("attachwarn_unreliable_copy_support")
                    ) { Text(stringResource(R.string.attachwarn_copy_support)) }
                }
                if (state.row.optOutSupported) {
                    Row {
                        Checkbox(checked = dontWarn, onCheckedChange = onDontWarnChanged, modifier = Modifier.testTag("attachwarn_unreliable_dontwarn"))
                        Text(stringResource(R.string.attachwarn_dont_warn))
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, modifier = Modifier.testTag("attachwarn_unreliable_cancel")) {
                Text(stringResource(R.string.attachwarn_cancel))
            }
        },
        confirmButton = {
            TextButton(onClick = onSendAnyway, modifier = Modifier.testTag("attachwarn_unreliable_send_anyway")) {
                Text(stringResource(R.string.attachwarn_send_anyway))
            }
        },
        modifier = Modifier.testTag("attachwarn_unreliable_popup")
    )
}

@Composable
fun AttachWarnFailsDialog(
    state: AttachWarnDialogState,
    onCopySupport: (String) -> Unit,
    onSeeResults: () -> Unit,
    onSendAnyway: () -> Unit,
    onCancel: () -> Unit
) {
    val body = stringResource(
        R.string.attachwarn_fails_body,
        state.providerLabel, state.row.attachmentType, state.row.lastTested ?: "unknown",
        state.row.attempts, state.row.statusesSeen.joinToString(", ")
    )
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.attachwarn_fails_title, state.providerLabel)) },
        text = {
            androidx.compose.foundation.layout.Column {
                Text(body)
                TextButton(
                    onClick = onSeeResults,
                    modifier = Modifier.testTag("attachwarn_fails_results")
                ) { Text(stringResource(R.string.attachwarn_see_results)) }
                TextButton(
                    onClick = onSendAnyway,
                    modifier = Modifier.testTag("attachwarn_fails_send_anyway")
                ) { Text(stringResource(R.string.attachwarn_send_anyway)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, modifier = Modifier.testTag("attachwarn_fails_cancel")) {
                Text(stringResource(R.string.attachwarn_cancel))
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCopySupport(supportMessage(state)) },
                modifier = Modifier.testTag("attachwarn_fails_copy_support")
            ) {
                Text(stringResource(R.string.attachwarn_copy_support))
            }
        },
        modifier = Modifier.testTag("attachwarn_fails_popup")
    )
    // Send anyway stays available next to Cancel per #757 TIER CORRECTION.
}
