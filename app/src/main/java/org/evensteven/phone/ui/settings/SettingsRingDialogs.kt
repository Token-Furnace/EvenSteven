package org.evensteven.phone.ui.settings

import android.media.RingtoneManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.ring.AccountRingSettings
import org.evensteven.phone.ring.RingTone
import org.evensteven.phone.ring.customToneLabel

private data class PreinstalledTone(val title: String, val uri: String)

/**
 * #844: per-account ring editor (one SIP account or one SIM). Tone choice
 * (system default / preinstalled / custom file), silent, vibrate and
 * vibrate-only. Edits are local until Save; the caller persists through
 * [org.evensteven.phone.data.RingSettingsRepository].
 */
@Composable
internal fun RingSettingsDialog(
    accountLabel: String,
    initial: AccountRingSettings,
    onPickCustomTone: (Uri) -> Result<String>,
    onSave: (AccountRingSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var tone by remember { mutableStateOf(initial.tone) }
    var silent by remember { mutableStateOf(initial.silent) }
    var vibrate by remember { mutableStateOf(initial.vibrate) }
    var vibrateOnly by remember { mutableStateOf(initial.vibrateOnly) }
    var customFile by remember {
        mutableStateOf((initial.tone as? RingTone.Custom)?.path)
    }

    val preinstalled = remember {
        runCatching {
            val manager = RingtoneManager(context)
            manager.setType(RingtoneManager.TYPE_RINGTONE)
            buildList {
                val cursor = manager.cursor
                while (cursor.moveToNext()) {
                    val uri = manager.getRingtoneUri(cursor.position) ?: continue
                    val title = cursor.getString(RingtoneManager.TITLE_COLUMN_INDEX)
                        ?: uri.lastPathSegment ?: uri.toString()
                    add(PreinstalledTone(title, uri.toString()))
                }
            }
        }.getOrDefault(emptyList())
    }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onPickCustomTone(uri).onSuccess { path ->
                tone = RingTone.Custom(path)
                customFile = path
            }
        }
    }

    val toneEnabled = !silent && !vibrateOnly

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ring_dialog_title, accountLabel)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = stringResource(R.string.ring_section_title),
                    style = MaterialTheme.typography.titleSmall
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = tone == RingTone.SystemDefault,
                            enabled = toneEnabled,
                            onClick = { tone = RingTone.SystemDefault }
                        )
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = tone == RingTone.SystemDefault,
                        enabled = toneEnabled,
                        onClick = { tone = RingTone.SystemDefault },
                        modifier = Modifier.testTag("ring_tone_system")
                    )
                    Text(
                        stringResource(R.string.ring_tone_system_default),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                preinstalled.forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = tone is RingTone.Preinstalled &&
                                    (tone as RingTone.Preinstalled).uri == item.uri,
                                enabled = toneEnabled,
                                onClick = { tone = RingTone.Preinstalled(item.uri) }
                            )
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = tone is RingTone.Preinstalled &&
                                (tone as RingTone.Preinstalled).uri == item.uri,
                            enabled = toneEnabled,
                            onClick = { tone = RingTone.Preinstalled(item.uri) },
                            modifier = Modifier.testTag("ring_tone_preinstalled")
                        )
                        Text(item.title, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = tone is RingTone.Custom,
                        enabled = toneEnabled,
                        onClick = {
                            if (tone !is RingTone.Custom) picker.launch(arrayOf("audio/*"))
                        },
                        modifier = Modifier.testTag("ring_tone_custom")
                    )
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.ring_tone_custom))
                        Text(
                            text = customFile?.let(::customToneLabel)
                                ?: stringResource(R.string.ring_tone_custom_none),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(
                        onClick = { picker.launch(arrayOf("audio/*")) },
                        enabled = toneEnabled,
                        modifier = Modifier.testTag("ring_pick_file")
                    ) {
                        Text(stringResource(R.string.ring_tone_pick))
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.ring_silent), modifier = Modifier.weight(1f))
                    Switch(
                        checked = silent,
                        onCheckedChange = {
                            silent = it
                            if (it) vibrateOnly = false
                        },
                        modifier = Modifier.testTag("ring_silent")
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.ring_vibrate), modifier = Modifier.weight(1f))
                    Switch(
                        checked = vibrate,
                        onCheckedChange = { vibrate = it },
                        modifier = Modifier.testTag("ring_vibrate")
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.ring_vibrate_only), modifier = Modifier.weight(1f))
                    Switch(
                        checked = vibrateOnly,
                        onCheckedChange = {
                            vibrateOnly = it
                            if (it) {
                                silent = false
                                vibrate = true
                            }
                        },
                        modifier = Modifier.testTag("ring_vibrate_only")
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        AccountRingSettings(
                            tone = tone,
                            silent = silent,
                            vibrate = vibrate,
                            vibrateOnly = vibrateOnly
                        )
                    )
                    onDismiss()
                },
                modifier = Modifier.testTag("ring_save")
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("ring_cancel")) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
