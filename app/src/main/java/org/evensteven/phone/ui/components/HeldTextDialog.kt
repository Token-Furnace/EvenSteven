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
 * Held-text dialog (PR #1098, owner spec): app open = dialog with the friendly
 * line, small reason, message text, More info = trace, Report, Close.
 * Shri wording pending for the friendly line; plumbing stays working.
 */
@Composable
fun HeldTextDialog(
    sender: String,
    body: String,
    reason: String,
    trace: String,
    onReport: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = sender, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column {
                Text(text = stringResource(R.string.held_text_friendly_line), textAlign = TextAlign.Start)
                Text(text = reason, style = MaterialTheme.typography.bodySmall)
                Text(text = body)
                TextButton(onClick = onReport, modifier = Modifier.testTag("held_text_report")) { Text(stringResource(R.string.report_title)) }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("held_text_close")) { Text(stringResource(R.string.close)) }
        },
    )
}
