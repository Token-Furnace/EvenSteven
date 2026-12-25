package org.evensteven.phone.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.SlowPhoneCaptions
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

/**
 * The captions row on a phone without a supported NPU (#834): off and greyed,
 * but the whole row stays tappable and answers with the NPU dialog instead of
 * turning captions on. One accessibility node for the row: title, the
 * not-available subtitle, role Switch, off, and the why-click.
 */
@Composable
internal fun CaptionsUnavailableRow(
    title: String,
    subtitle: String,
    whyLabel: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_captions_unavailable_row")
            .semantics { onClick(label = whyLabel) { onClick(); true } }
            // Always off: a tap only reports itself, the value never moves.
            .toggleable(value = false, role = Role.Switch, onValueChange = { onClick() })
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(10.dp))
        // Drawn greyed and without a tap of its own: the row is the one control.
        Switch(checked = false, onCheckedChange = null, enabled = false)
    }
}

/**
 * Why captions cannot be turned on (#834): the one button says Close.
 */
@Composable
internal fun CaptionsNpuDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("settings_captions_npu_dialog"),
        title = { Text(stringResource(R.string.captions_npu_title)) },
        text = { Text(stringResource(R.string.captions_npu_body)) },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("settings_captions_npu_dialog_close"),
            ) { Text(stringResource(R.string.close)) }
        },
    )
}

/**
 * The old speech model left behind before captions needed an NPU (#834):
 * unused now, removable by tap. [sizeMb] is its real size on disk.
 */
@Composable
internal fun CaptionsOldModelRow(sizeMb: Int, onDelete: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_captions_old_model")
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.captions_old_model_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
            )
            Text(
                stringResource(R.string.captions_old_model_size, sizeMb),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DeleteCaptionsModelButton(onDelete)
    }
}

/** Pure rules for changing the slow-phone choice (#834). */
internal object SlowPhoneCaptionsRules {
    /** Audio is only ever stored under MY_SIDE_LATER, so leaving it deletes what waits. */
    fun deletesAudio(from: SlowPhoneCaptions, to: SlowPhoneCaptions): Boolean =
        from == SlowPhoneCaptions.MY_SIDE_LATER && to != from

    fun needsConfirmation(from: SlowPhoneCaptions, to: SlowPhoneCaptions, pending: Int): Boolean =
        deletesAudio(from, to) && pending > 0
}

/**
 * What to do when this phone cannot caption both sides live (#834).
 * [onChoose] gets the choice first; [onDeleteSavedAudio] follows when the user
 * leaves MY_SIDE_LATER, also at [pendingAudio] 0 because the count can be stale.
 * [onCheckAgain] null hides the button.
 */
@Composable
internal fun SlowPhoneCaptionsSettings(
    speed: CaptionSpeed,
    choice: SlowPhoneCaptions,
    pendingAudio: Int,
    onChoose: (SlowPhoneCaptions) -> Unit,
    onDeleteSavedAudio: () -> Unit,
    onCheckAgain: (() -> Unit)?,
    /** #834: without a supported NPU only the saved-audio delete stays. */
    showChoices: Boolean = true,
) {
    // What the open confirmation will switch to; null = only delete.
    var confirmOpen by rememberSaveable { mutableStateOf(false) }
    var confirmChoice by rememberSaveable { mutableStateOf<SlowPhoneCaptions?>(null) }

    fun apply(to: SlowPhoneCaptions) {
        onChoose(to)
        if (SlowPhoneCaptionsRules.deletesAudio(choice, to)) onDeleteSavedAudio()
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        if (showChoices) {
            Text(
                stringResource(
                    when (speed) {
                        CaptionSpeed.FAST -> R.string.caption_speed_fast
                        CaptionSpeed.SLOW -> R.string.caption_speed_slow
                        CaptionSpeed.UNKNOWN -> R.string.caption_speed_unknown
                    }
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("settings_caption_speed"),
            )
            if (onCheckAgain != null) {
                TextButton(
                    onClick = onCheckAgain,
                    modifier = Modifier.testTag("settings_caption_speed_check"),
                ) { Text(stringResource(R.string.caption_speed_check_again)) }
            }
            Text(
                stringResource(R.string.slow_captions_setting_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(top = 6.dp),
            )
            SlowPhoneCaptions.entries.forEach { option ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(selected = option == choice, role = Role.RadioButton) {
                            when {
                                option == choice -> Unit
                                SlowPhoneCaptionsRules.needsConfirmation(choice, option, pendingAudio) -> {
                                    confirmChoice = option
                                    confirmOpen = true
                                }
                                else -> apply(option)
                            }
                        }
                        .testTag("settings_slow_captions_${option.name.lowercase()}")
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = option == choice,
                        onClick = null,
                        modifier = Modifier.testTag("settings_slow_captions_radio_${option.name.lowercase()}"),
                    )
                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                        Text(
                            stringResource(
                                when (option) {
                                    SlowPhoneCaptions.ASK -> R.string.slow_captions_ask
                                    SlowPhoneCaptions.MY_SIDE_LATER -> R.string.slow_captions_later
                                    SlowPhoneCaptions.OTHER_PERSON_ONLY -> R.string.slow_captions_other
                                    SlowPhoneCaptions.OFF -> R.string.slow_captions_off
                                }
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        val body = when (option) {
                            SlowPhoneCaptions.MY_SIDE_LATER -> R.string.slow_captions_later_body
                            SlowPhoneCaptions.OTHER_PERSON_ONLY -> R.string.slow_captions_other_body
                            SlowPhoneCaptions.ASK, SlowPhoneCaptions.OFF -> null
                        }
                        if (body != null) {
                            Text(
                                stringResource(body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        if (pendingAudio > 0) {
            Text(
                stringResource(R.string.slow_captions_pending, pendingAudio),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("settings_slow_captions_pending"),
            )
            TextButton(
                onClick = {
                    confirmChoice = null
                    confirmOpen = true
                },
                modifier = Modifier.testTag("settings_slow_captions_delete"),
            ) { Text(stringResource(R.string.slow_captions_delete)) }
        }
    }
    if (confirmOpen) {
        AlertDialog(
            onDismissRequest = { confirmOpen = false },
            modifier = Modifier.testTag("settings_slow_captions_confirm"),
            title = { Text(stringResource(R.string.slow_captions_delete_title)) },
            text = { Text(stringResource(R.string.slow_captions_delete_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmOpen = false
                        confirmChoice?.let(::apply) ?: onDeleteSavedAudio()
                    },
                    modifier = Modifier.testTag("settings_slow_captions_confirm_delete"),
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmOpen = false },
                    modifier = Modifier.testTag("settings_slow_captions_confirm_cancel"),
                ) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
