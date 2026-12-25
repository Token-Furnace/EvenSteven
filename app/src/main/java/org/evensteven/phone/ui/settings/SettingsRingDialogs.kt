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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingTone
import org.evensteven.phone.ui.ring.customToneLabel
import java.io.File

private data class PreinstalledTone(val title: String, val uri: String)

/**
 * #844: per-account ring editor (one SIP account or one SIM). Tone choice
 * (system default / preinstalled / custom file), silent, vibrate and
 * vibrate-only. Edits are local until Save; the caller persists through
 * RingSettingsRepository.
 *
 * A custom file is copied into app storage as soon as it is picked, so a
 * cancelled or replaced pick deletes the copy again: Cancel really cancels and
 * never leaves orphan files. A chosen file that has since vanished is called
 * out - the ring resolver falls back to the system default, never silence.
 */
@Composable
internal fun RingSettingsDialog(
    accountLabel: String,
    initial: AccountRingSettings,
    onPickCustomTone: (Uri) -> Result<String>,
    onSave: (AccountRingSettings) -> Unit,
    onDismiss: () -> Unit,
    // The tone for unwanted callers is only a tone: silence and vibration stay the line's own.
    toneOnly: Boolean = false,
) {
    val context = LocalContext.current
    var tone by remember { mutableStateOf(initial.tone) }
    var toggles by remember { mutableStateOf(RingToggleState.of(initial)) }
    val initialCustomPath = remember { (initial.tone as? RingTone.Custom)?.path }
    var customFile by remember { mutableStateOf(initialCustomPath) }
    // #844: file imported in this dialog (not yet saved); deleted again on
    // Cancel or when the pick is replaced/superseded.
    var importedFile by remember { mutableStateOf<String?>(null) }
    // #844: a pick/copy failure must not be silent.
    var pickFailed by remember { mutableStateOf(false) }

    fun discardImported(keep: String? = null) {
        importedFile
            ?.takeIf { it != initialCustomPath && it != keep }
            ?.let { runCatching { File(it).delete() } }
        importedFile = null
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
            onPickCustomTone(uri)
                .onSuccess { path ->
                    val previous = importedFile
                    if (previous != null && previous != path && previous != initialCustomPath) {
                        runCatching { File(previous).delete() }
                    }
                    importedFile = path
                    tone = RingTone.Custom(path)
                    customFile = path
                    pickFailed = false
                }
                .onFailure { pickFailed = true }
        }
    }

    val cancel = {
        discardImported()
        onDismiss()
    }

    val toneEnabled = !toggles.silent && !toggles.vibrateOnly
    val customMissing = tone is RingTone.Custom &&
        customFile?.let { !File(it).exists() } == true

    val silentLabel = stringResource(R.string.ring_silent)
    val vibrateLabel = stringResource(R.string.ring_vibrate)
    val vibrateOnlyLabel = stringResource(R.string.ring_vibrate_only)

    AlertDialog(
        onDismissRequest = cancel,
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
                        .fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(
                            selected = tone == RingTone.SystemDefault,
                            enabled = toneEnabled,
                            role = Role.RadioButton,
                            onClick = { tone = RingTone.SystemDefault }
                        )
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = tone == RingTone.SystemDefault,
                        enabled = toneEnabled,
                        onClick = null,
                        modifier = Modifier.padding(12.dp).testTag("ring_tone_system")
                    )
                    Text(
                        stringResource(R.string.ring_tone_system_default),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                preinstalled.forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(
                                selected = tone is RingTone.Preinstalled &&
                                    (tone as RingTone.Preinstalled).uri == item.uri,
                                enabled = toneEnabled,
                                role = Role.RadioButton,
                                onClick = { tone = RingTone.Preinstalled(item.uri) }
                            )
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = tone is RingTone.Preinstalled &&
                                (tone as RingTone.Preinstalled).uri == item.uri,
                            enabled = toneEnabled,
                            onClick = null,
                            modifier = Modifier.padding(12.dp).testTag("ring_tone_preinstalled")
                        )
                        Text(item.title, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .selectable(
                            selected = tone is RingTone.Custom,
                            enabled = toneEnabled,
                            role = Role.RadioButton,
                            onClick = { if (tone !is RingTone.Custom) picker.launch(arrayOf("audio/*")) }
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = tone is RingTone.Custom,
                        enabled = toneEnabled,
                        onClick = null,
                        modifier = Modifier.padding(12.dp).testTag("ring_tone_custom")
                    )
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.ring_tone_custom))
                        Text(
                            text = customFile?.let(::customToneLabel)
                                ?: stringResource(R.string.ring_tone_custom_none),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (customMissing) {
                            // #844: the file is gone; ringing falls back to the
                            // system default tone, so say that instead of
                            // pretending the custom tone still works.
                            Text(
                                text = stringResource(R.string.ring_tone_custom_missing),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (pickFailed) {
                            Text(
                                text = stringResource(R.string.ring_tone_pick_failed),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    TextButton(
                        onClick = { picker.launch(arrayOf("audio/*")) },
                        enabled = toneEnabled,
                        modifier = Modifier.testTag("ring_pick_file")
                    ) {
                        Text(stringResource(R.string.ring_tone_pick))
                    }
                }

                if (!toneOnly) {
                    Spacer(Modifier.height(8.dp))
                    RingSwitchRow(
                        label = silentLabel,
                        checked = toggles.silent,
                        onCheckedChange = { toggles = toggles.withToggle(RingToggle.SILENT, it) },
                        testTag = "ring_silent"
                    )
                    RingSwitchRow(
                        label = vibrateLabel,
                        // Vibrate-only forces vibration in the resolver; show it
                        // on but don't let the two switches fight each other.
                        checked = toggles.vibrate || toggles.vibrateOnly,
                        enabled = !toggles.vibrateOnly,
                        onCheckedChange = { toggles = toggles.withToggle(RingToggle.VIBRATE, it) },
                        testTag = "ring_vibrate"
                    )
                    RingSwitchRow(
                        label = vibrateOnlyLabel,
                        checked = toggles.vibrateOnly,
                        onCheckedChange = { toggles = toggles.withToggle(RingToggle.VIBRATE_ONLY, it) },
                        testTag = "ring_vibrate_only"
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val updated = toggles.toSettings(tone)
                    discardImported(keep = (updated.tone as? RingTone.Custom)?.path)
                    onSave(updated)
                    onDismiss()
                },
                modifier = Modifier.testTag("ring_save")
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = cancel, modifier = Modifier.testTag("ring_cancel")) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

/** #844/#1192: one labeled switch row; the toggleable row itself is the single stop. */
@Composable
private fun RingSwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // #1192: the Switch below is visual only, so Material's 48dp touch box
            // is gone; keep the row's own touch target at the touchable minimum.
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange
            )
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled
        )
    }
}
