package org.evensteven.phone.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R

/**
 * Held-text dialog (#1098), laid out like [CallFailureDialog] as Shri approved on
 * 27 December 2026 (SHRI27 update 2, unsaved-text-popup-v2.png), top to bottom:
 *   1) "This message is not saved" / "It will be gone when you discard it."
 *   2) "From:" sender, then the full text
 *   3) small line: Android's error name, or "Android gave no reason"
 *   4) "More info", replaced on tap by time, SIM, full error and "Report a problem"
 *   5) buttons "Copy text", "Discard"
 * Discard replaces Close: removes message and notification, no confirmation popup, no retry.
 * Leaving the app or tapping outside does not dismiss; notification stays until Discard.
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
    val refused = sender.isEmpty() && body.isEmpty() && reason.isNotEmpty()
    val small = if (refused) reason.substringAfter('\n', "")
    else reason.ifEmpty { stringResource(R.string.held_text_android_no_reason) }

    AlertDialog(
        onDismissRequest = { /* tapping outside does not dismiss */ },
        icon = {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = if (refused) reason.substringBefore('\n') else stringResource(R.string.held_text_warning_top),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                if (!refused) Text(
                    text = stringResource(R.string.held_text_warning_second),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        },
        text = {
            // Scrolls as a whole too: in landscape or at the largest text size the
            // parts under the message do not fit, and must stay reachable.
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (!refused) MessageCard(sender, body)
                if (small.isNotEmpty()) Text(
                    text = small,
                    modifier = Modifier.padding(top = 12.dp),
                    style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center,
                )
                HeldTextMoreInfo(trace.orEmpty(), onReport)
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDiscard,
                modifier = Modifier.testTag("held_text_discard"),
            ) {
                Text(stringResource(if (refused) R.string.close else R.string.held_text_discard))
            }
        },
        dismissButton = if (refused) null else {
            {
                TextButton(
                    onClick = onCopyText,
                    modifier = Modifier.testTag("held_text_copy_text"),
                ) {
                    Text(stringResource(R.string.held_text_copy_text))
                }
            }
        },
    )
}

/** Sender and words. A long text scrolls in here, so the reason and "More info" stay in view. */
@Composable
private fun MessageCard(sender: String, body: String) {
    val bodyLines = remember(body) { body.split('\n') }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.Start) {
            Text(
                text = stringResource(R.string.held_text_from_label) + " " + sender,
                style = MaterialTheme.typography.bodySmall,
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.Start,
            ) {
                bodyLines.forEach { line ->
                    Text(
                        text = line.ifEmpty { " " },
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

/** "More info", replaced on tap by [trace] and "Report a problem". */
@Composable
private fun HeldTextMoreInfo(trace: String, onReport: () -> Unit) {
    var shown by rememberSaveable { mutableStateOf(false) }
    if (!shown) {
        TextButton(
            onClick = { shown = true },
            modifier = Modifier.testTag("held_text_more_info"),
        ) {
            Text(stringResource(R.string.notif_more_info))
        }
        return
    }
    Text(
        text = trace,
        modifier = Modifier.padding(top = 12.dp),
        style = MaterialTheme.typography.bodySmall,
        textAlign = TextAlign.Center,
    )
    TextButton(
        onClick = onReport,
        modifier = Modifier.testTag("held_text_report_problem"),
    ) {
        Text(stringResource(R.string.held_text_report_problem))
    }
}
