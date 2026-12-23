package org.evensteven.phone.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.service.moonshine.MoonshineModelDownloader.Reason
import org.evensteven.phone.service.moonshine.MoonshineModelManifest
import org.evensteven.phone.service.moonshine.MoonshineModelProvisioner.State

internal val CAPTIONS_MODEL_MB: Int =
    (MoonshineModelManifest.SIZES.values.sum() / 1_000_000L).toInt()

/**
 * Asked every time captions are switched on (#834): both people are written
 * down, and only the user can tell the other person. [downloadNeeded] adds the
 * model download, so its size is known before any byte is fetched.
 */
@Composable
internal fun CaptionsConsentDialog(
    downloadNeeded: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("settings_captions_consent"),
        title = { Text(stringResource(R.string.captions_consent_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.captions_consent_body))
                if (downloadNeeded) {
                    Text(
                        stringResource(R.string.captions_download_size, CAPTIONS_MODEL_MB),
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("settings_captions_consent_confirm"),
            ) { Text(stringResource(R.string.captions_consent_confirm)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("settings_captions_consent_cancel"),
            ) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** Download progress or the reason it stopped; nothing while idle or ready. */
@Composable
internal fun CaptionsDownloadStatus(state: State, onCancel: () -> Unit, onRetry: () -> Unit) {
    when (state) {
        is State.Running -> Column(Modifier.fillMaxWidth()) {
            val fraction = state.doneBytes.toFloat() / state.totalBytes.coerceAtLeast(1L)
            Text(
                stringResource(
                    R.string.captions_download_progress,
                    (fraction * 100).toInt(),
                    CAPTIONS_MODEL_MB,
                ),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("settings_captions_download_progress"),
            )
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            )
            TextButton(
                onClick = onCancel,
                modifier = Modifier.testTag("settings_captions_download_cancel"),
            ) { Text(stringResource(R.string.cancel)) }
        }
        is State.Failed -> Column(Modifier.fillMaxWidth()) {
            Text(
                stringResource(
                    when (state.reason) {
                        Reason.NETWORK -> R.string.captions_download_failed_network
                        Reason.NO_SPACE -> R.string.captions_download_failed_space
                        Reason.CORRUPT, Reason.STORAGE -> R.string.captions_download_failed_file
                    }
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("settings_captions_download_error"),
            )
            TextButton(
                onClick = onRetry,
                modifier = Modifier.testTag("settings_captions_download_retry"),
            ) { Text(stringResource(R.string.captions_engine_download_model)) }
        }
        State.Idle, State.Ready -> Unit
    }
}

@Composable
internal fun DeleteCaptionsModelButton(onDelete: () -> Unit) {
    TextButton(
        onClick = onDelete,
        modifier = Modifier.testTag("settings_captions_delete_model"),
    ) { Text(stringResource(R.string.captions_delete_model)) }
}

/**
 * The SIM lines, shown with captions switched off for good and an "i" that says
 * why (#834).
 *
 * Android's reference for `MediaRecorder.AudioSource.VOICE_CALL`: "Capturing from
 * VOICE_CALL source requires the Manifest.permission.CAPTURE_AUDIO_OUTPUT
 * permission. This permission is reserved for use by system components and is not
 * available to third-party applications."
 * https://developer.android.com/reference/android/media/MediaRecorder.AudioSource#VOICE_CALL
 *
 * "Sharing audio input" says the same from the other side: an app can capture the
 * voice call "if it is a privileged (pre-installed) app with permission
 * CAPTURE_AUDIO_OUTPUT".
 * https://developer.android.com/media/platform/sharing-audio-input
 */
@Composable
internal fun CaptionsSimLineRows(simLabels: List<String>) {
    var showReason by rememberSaveable { mutableStateOf(false) }
    simLabels.forEachIndexed { index, label ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // The whole row answers, so trying the switch explains itself.
                .clickable { showReason = true }
                .testTag("settings_captions_sim_row_$index")
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Text(
                    stringResource(R.string.captions_sim_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = { showReason = true },
                modifier = Modifier.testTag("settings_captions_sim_info_$index"),
            ) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = stringResource(R.string.captions_sim_info_description, label),
                )
            }
            // The row text already says "not available"; a second, silent
            // switch node would only confuse TalkBack.
            Switch(
                checked = false,
                onCheckedChange = null,
                enabled = false,
                modifier = Modifier.clearAndSetSemantics { },
            )
        }
    }
    if (showReason) {
        AlertDialog(
            onDismissRequest = { showReason = false },
            modifier = Modifier.testTag("settings_captions_sim_reason"),
            title = { Text(stringResource(R.string.captions_sim_unavailable)) },
            text = { Text(stringResource(R.string.captions_sim_info_body)) },
            confirmButton = {
                TextButton(
                    onClick = { showReason = false },
                    modifier = Modifier.testTag("settings_captions_sim_reason_close"),
                ) { Text(stringResource(R.string.close)) }
            },
        )
    }
}
