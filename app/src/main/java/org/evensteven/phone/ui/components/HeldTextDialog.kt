package org.evensteven.phone.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import org.evensteven.phone.R

/**
 * Held-text dialog (#1098, owner spec SHRI27 update 2):
 * App open = popup with:
 *   1) warning box at top: "This message is not saved" / "It will be gone when you discard it."
 *   2) "From:" sender, then full text
 *   3) small line: error name, or "Android gave no reason"
 *   4) buttons "More info", "Copy text", "Discard"
 * Discard replaces Close: removes message and notification, no confirmation popup, no retry.
 * Leaving the app or tapping outside must not discard; notification stays until Discard.
 */
@Composable
fun HeldTextDialog(
    sender: String,
    body: String,
    reason: String,
    trace: String?,
    onReport: () -> Unit,
    onCopyText: () -> Unit,
    onDiscard: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { /* do nothing - tapping outside does not dismiss */ },
        title = {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = androidx.compose.ui.Alignment.Start
            ) {
                Text(
                    text = stringResource(R.string.held_text_warning_top),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = androidx.compose.ui.text.style.FontWeight.Bold,
                )
                Text(
                    text = stringResource(R.string.held_text_warning_second),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        text = {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = androidx.compose.ui.Alignment.Start
            ) {
                // "From:" sender line
                Text(
                    text = stringResource(R.string.held_text_from_label) + " " + sender,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = androidx.compose.ui.text.style.FontWeight.Bold,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyLarge,
                )
                // Small line: error name or "Android gave no reason"
                Text(
                    text = reason.takeIf { it.isNotEmpty() } ?: stringResource(R.string.held_text_android_no_reason),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDiscard,
                modifier = Modifier.testTag("held_text_discard"),
            ) {
                Text(stringResource(R.string.held_text_discard))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { onReport() },
                modifier = Modifier.testTag("held_text_report"),
            ) {
                Text(stringResource(R.string.held_text_report_problem))
            }
        },
        secondaryButton = {
            TextButton(
                onClick = onCopyText,
                modifier = Modifier.testTag("held_text_copy"),
            ) {
                Text(stringResource(R.string.held_text_copy_text))
            }
        },
    )
}
