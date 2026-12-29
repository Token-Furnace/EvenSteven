package org.evensteven.phone.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R

/**
 * Held-text dialog (#1098, owner spec SHRI27 update 2):
 * App open = popup with:
 *   1) warning box at top: "This message is not saved" / "It will be gone when you discard it."
 *   2) "From:" sender, then full text
 *   3) small line: error name, or "Android gave no reason"
 *   4) buttons "More info", "Copy text", "Discard"
 * Discard replaces Close: removes message and notification, no confirmation popup, no retry.
 * Leaving the app or tapping outside does not dismiss; notification stays until Discard.
 * "Report a problem" sits under More info.
 * A text Android refused has no sender and no words here: the popup then repeats its notice, with Close.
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
    var showMoreInfo by remember { mutableStateOf(false) }
    val bodyLines = remember(body) { body.split('\n') }
    val refused = sender.isEmpty() && body.isEmpty() && reason.isNotEmpty()

    AlertDialog(
        onDismissRequest = { /* tapping outside does not dismiss */ },
        title = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.Start) {
                if (refused) Text(
                    text = reason.substringBefore('\n'),
                    style = MaterialTheme.typography.titleMedium,
                ) else Text(
                    text = stringResource(R.string.held_text_warning_top),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                )
                if (!refused) Text(
                    text = stringResource(R.string.held_text_warning_second),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.Start) {
                // From: sender line
                if (!refused) Text(
                    text = stringResource(R.string.held_text_from_label) + " " + sender,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                )
                // Keep the warning, sender, reason, and actions fixed while long text scrolls.
                if (!refused) Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = androidx.compose.ui.Alignment.Start,
                ) {
                    bodyLines.forEach { line ->
                        Text(
                            text = line.ifEmpty { " " },
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                // Small line: error name or "Android gave no reason"
                Text(
                    text = if (refused) reason.substringAfter('\n', "")
                    else reason.ifEmpty { stringResource(R.string.held_text_android_no_reason) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // More info section
                if (showMoreInfo) {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.Start) {
                        Text(text = trace.orEmpty(), style = MaterialTheme.typography.bodySmall)
                        TextButton(
                            onClick = onReport,
                            modifier = Modifier.testTag("held_text_report_problem"),
                        ) {
                            Text(stringResource(R.string.held_text_report_problem))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDiscard,
                modifier = Modifier.testTag("held_text_discard"),
            ) {
                Text(stringResource(if (refused) R.string.held_text_close else R.string.held_text_discard))
            }
        },
        dismissButton = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Start,
            ) {
                TextButton(
                    onClick = { showMoreInfo = true },
                    modifier = Modifier.testTag("held_text_more_info"),
                ) {
                    Text(stringResource(R.string.notif_more_info))
                }
                if (!refused) TextButton(
                    onClick = onCopyText,
                    modifier = Modifier.testTag("held_text_copy_text"),
                ) {
                    Text(stringResource(R.string.held_text_copy_text))
                }
            }
        },
    )
}
