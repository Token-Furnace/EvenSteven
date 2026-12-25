package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R

/** "What you agree to": the plain summary, licence-B.md section 4. */
@Composable
internal fun NpuSummaryDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("settings_npu_summary_dialog"),
        title = { Text(stringResource(R.string.npu_summary_title)) },
        text = {
            Text(
                stringResource(R.string.npu_summary_body),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("settings_npu_summary_close"),
            ) { Text(stringResource(R.string.close)) }
        },
    )
}

/** The full licence called [name], read from the app asset so it works offline. */
@Composable
internal fun NpuLicenceViewer(name: String, text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("settings_npu_licence_viewer"),
        title = { Text(name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(text)
                Text(
                    stringResource(R.string.npu_licence_viewer_english),
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("settings_npu_licence_viewer_close"),
            ) { Text(stringResource(R.string.close)) }
        },
    )
}
