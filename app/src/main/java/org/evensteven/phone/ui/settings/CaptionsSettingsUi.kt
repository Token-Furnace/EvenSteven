package org.evensteven.phone.ui.settings

import android.os.Build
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.service.npucaption.CpuCaptions
import org.evensteven.phone.labcontrol.LabControl
import org.evensteven.phone.model.SlowPhoneCaptions

/**
 * Asked every time captions are switched on (#834): both people are written
 * down, and only the user can tell the other person. [npuPack] adds the model
 * download, so its size is known before any byte is fetched. On the CPU route
 * ([cpuRoute]) the text says what differs there: battery, warmth, and text
 * that is kept only when saved.
 */
@Composable
internal fun CaptionsConsentDialog(
    npuPack: org.evensteven.phone.service.npucaption.NpuModelPack? = null,
    cpuRoute: Boolean = org.evensteven.phone.service.npucaption.NpuModelPacks.cpuRoute(),
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("settings_captions_consent"),
        title = { Text(stringResource(R.string.captions_consent_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(
                        if (cpuRoute) R.string.captions_cpu_consent_body else R.string.captions_consent_body,
                    ),
                )
                // Packs without their own licence screen show the size further down.
                npuPack?.takeIf { cpuRoute && it.licence.needsAcceptance }?.let { pack ->
                    Text(
                        stringResource(R.string.npu_consent_size, pack.downloadMb),
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
                // Switch-on builds only: the paired-device note is shown
                // when the LabControl variant provides it (null off).
                LabControl.captionConsentNote(LocalContext.current)?.let { note ->
                    Text(text = note, modifier = Modifier.padding(top = 8.dp))
                }
                npuPack?.takeIf { !it.licence.needsAcceptance }?.let { pack ->
                    val context = androidx.compose.ui.platform.LocalContext.current
                    val notice = remember(pack) {
                        runCatching { org.evensteven.phone.service.npucaption.NpuCaptionModel.noticeText(context, pack) }
                            .getOrDefault("")
                    }
                    var showLicence by rememberSaveable { mutableStateOf(false) }
                    Text(
                        stringResource(R.string.npu_consent_size, pack.downloadMb),
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    if (pack.language == "en") {
                        Text(
                            stringResource(R.string.npu_consent_english_only),
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Text(
                        notice,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    TextButton(
                        onClick = { showLicence = true },
                        modifier = Modifier.testTag("settings_captions_consent_licence_link"),
                    ) { Text(stringResource(R.string.npu_read_full_licence)) }
                    if (showLicence) {
                        val text = runCatching {
                            org.evensteven.phone.service.npucaption.NpuCaptionModel.licenceText(context, pack)
                        }.getOrDefault("")
                        NpuLicenceViewer(name = pack.licence.id, text = text, onDismiss = { showLicence = false })
                    }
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
    testTag: String = "settings_captions_unavailable_row",
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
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
 * Why captions cannot be turned on (#834): one button, OK or Close.
 * Before Android 12 the chip cannot be identified, so the text names both
 * needs; a newer Android alone is not enough (#1357).
 */
@Composable
internal fun CaptionsNpuDialog(
    sdkInt: Int = Build.VERSION.SDK_INT,
    /**
     * The build can also caption on the CPU, so a phone that gets here passed
     * neither check: no working NPU, and too slow or too little memory (#1543).
     */
    cpuRouteInBuild: Boolean = CpuCaptions.ENABLED,
    onDismiss: () -> Unit,
) {
    val oldAndroid = sdkInt < Build.VERSION_CODES.S
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("settings_captions_npu_dialog"),
        title = {
            Text(
                stringResource(
                    when {
                        oldAndroid -> R.string.captions_unavailable_subtitle
                        cpuRouteInBuild -> R.string.captions_cpu_unavailable_title
                        else -> R.string.captions_npu_title
                    },
                ),
            )
        },
        text = {
            Text(
                stringResource(
                    when {
                        oldAndroid -> R.string.captions_old_android_body
                        cpuRouteInBuild -> R.string.captions_cpu_unavailable_body
                        else -> R.string.captions_npu_body
                    },
                ),
            )
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("settings_captions_npu_dialog_close"),
            ) {
                Text(stringResource(if (cpuRouteInBuild && !oldAndroid) android.R.string.ok else R.string.close))
            }
        },
    )
}

/**
 * Wallpaper colours before Android 12 (#1357): greyed and off, and a tap says
 * which Android version they need.
 */
@Composable
internal fun DynamicColorUnavailableRow() {
    var showWhy by rememberSaveable { mutableStateOf(false) }
    CaptionsUnavailableRow(
        title = stringResource(R.string.dynamic_color_title),
        subtitle = stringResource(R.string.dynamic_color_subtitle),
        whyLabel = stringResource(R.string.dynamic_color_why),
        testTag = "settings_dynamic_color_unavailable_row",
        onClick = { showWhy = true },
    )
    if (showWhy) {
        AlertDialog(
            onDismissRequest = { showWhy = false },
            modifier = Modifier.testTag("settings_dynamic_color_dialog"),
            title = { Text(stringResource(R.string.captions_unavailable_subtitle)) },
            text = { Text(stringResource(R.string.dynamic_color_old_android_body)) },
            confirmButton = {
                TextButton(
                    onClick = { showWhy = false },
                    modifier = Modifier.testTag("settings_dynamic_color_dialog_close"),
                ) { Text(stringResource(R.string.close)) }
            },
        )
    }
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

/**
 * What to do when this phone cannot caption both sides live (#834).
 * [onChoose] stores the choice.
 */
@Composable
internal fun SlowPhoneCaptionsSettings(
    choice: SlowPhoneCaptions,
    onChoose: (SlowPhoneCaptions) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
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
                        if (option != choice) onChoose(option)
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
                                SlowPhoneCaptions.OTHER_PERSON_ONLY -> R.string.slow_captions_other
                                SlowPhoneCaptions.OFF -> R.string.slow_captions_off
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val body = when (option) {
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
}
