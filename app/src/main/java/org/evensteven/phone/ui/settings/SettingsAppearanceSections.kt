package org.evensteven.phone.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.R
import org.evensteven.shell.ui.R as ShellR
import org.evensteven.phone.data.CaptionsEngineAvailability
import org.evensteven.phone.data.CaptionsEngineVerdict
import org.evensteven.phone.model.CaptionsEngine
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.service.moonshineEngineBundled

/**
 * Strict call-routing block. Inputs are only the four values this block renders;
 * [onForceEmergencyToggled] is the sheet-level event (enable applies immediately,
 * disable is intercepted by the sheet to show the emergency confirmation dialog).
 */
internal data class RoutingSectionState(
    val forceEmergencyViaSim: Boolean,
    val listTapBehavior: ListTapBehavior,
    val dialpadCallButtonMode: DialpadCallButtonMode,
    val openDialpadOnStart: Boolean
)

@Composable
internal fun RoutingSettingsSection(
    state: RoutingSectionState,
    onForceEmergencyToggled: (Boolean) -> Unit,
    onSetListTapBehavior: (ListTapBehavior) -> Unit,
    onSetDialpadCallButtonMode: (DialpadCallButtonMode) -> Unit,
    onSetOpenDialpadOnStart: (Boolean) -> Unit
) {
    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(Modifier.height(14.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Rounded.Security,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        SettingsSectionHeader(title = stringResource(R.string.routing_section_title))
    }
    Spacer(Modifier.height(8.dp))

    SettingsSwitchRow(
        title = stringResource(R.string.emergency_sim_title),
        subtitle = stringResource(R.string.emergency_sim_subtitle),
        checked = state.forceEmergencyViaSim,
        onCheckedChange = onForceEmergencyToggled,
        testTag = "settings_routing_emergency_switch"
    )

    Spacer(Modifier.height(10.dp))
    Text(
        text = stringResource(R.string.tap_behavior_title),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Medium
    )
    Spacer(Modifier.height(4.dp))

    val tapOptions = listOf(
        ListTapBehavior.SMART_REMEMBER to R.string.tap_behavior_smart,
        ListTapBehavior.ALWAYS_SELECTED_LINE to R.string.tap_behavior_selected,
        ListTapBehavior.ALWAYS_ASK to R.string.tap_behavior_ask
    )
    tapOptions.forEach { (behavior, labelRes) ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable { onSetListTapBehavior(behavior) }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = state.listTapBehavior == behavior,
                onClick = { onSetListTapBehavior(behavior) }
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }

    Spacer(Modifier.height(10.dp))
    Text(
        text = stringResource(R.string.dialpad_button_mode_title),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Medium
    )
    Spacer(Modifier.height(4.dp))

    val dialpadModes = listOf(
        DialpadCallButtonMode.SELECTED_LINE to R.string.dialpad_mode_single,
        DialpadCallButtonMode.SIM_AND_SIP to R.string.dialpad_mode_dual
    )
    dialpadModes.forEach { (mode, labelRes) ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable { onSetDialpadCallButtonMode(mode) }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = state.dialpadCallButtonMode == mode,
                onClick = { onSetDialpadCallButtonMode(mode) }
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }

    Spacer(Modifier.height(6.dp))
    SettingsSwitchRow(
        title = stringResource(R.string.open_dialpad_on_start_title),
        subtitle = stringResource(R.string.open_dialpad_on_start_subtitle),
        checked = state.openDialpadOnStart,
        onCheckedChange = onSetOpenDialpadOnStart,
        testTag = "settings_routing_open_dialpad_switch"
    )
}

/**
 * Appearance & audio block. [showDynamicColor] is the caller's SDK gate
 * (Build.VERSION_CODES.S+) so this composable stays platform-free.
 *
 * Theme choice is shared with the shell: [ThemeMode] is the shell-settings
 * enum persisted by ShellPreferences, and labels come from shell-ui strings
 * (ShellR); the sheet's onSetThemeMode callback writes through
 * SettingsRepository.setThemeMode -> ShellPreferences.themeMode, the same
 * storage ShellScreen reads/writes. No shell edits needed.
 */
internal data class AppearanceSectionState(
    val themeMode: ThemeMode,
    val dialpadSkin: DialpadSkin,
    val dynamicColor: Boolean,
    val showDynamicColor: Boolean,
    val customRingbackEnabled: Boolean,
    val customRingbackHasPath: Boolean,
    val customRingbackName: String?,
    val autoStartSipOnBoot: Boolean,
    val nothingGlyphEnabled: Boolean,
    val recordingConsentEnabled: Boolean = false, // #60 persisted opt-in (producer)
    // NPU-transcript spike toggle: default-off developer switch; see TranscriptTap.
    val transcriptTapEnabled: Boolean = false
)

@Composable
internal fun AppearanceSettingsSection(
    state: AppearanceSectionState,
    onSetThemeMode: (ThemeMode) -> Unit,
    onSetDialpadSkin: (DialpadSkin) -> Unit,
    onSetDynamicColor: (Boolean) -> Unit,
    onCustomRingbackToggled: (Boolean) -> Unit,
    onPickRingbackClick: () -> Unit,
    onResetRingback: () -> Unit,
    onOpenAudioCodecs: () -> Unit,
    onSetAutoStartSip: (Boolean) -> Unit,
    onSetGlyphEnabled: (Boolean) -> Unit,
    onSetRecordingConsentEnabled: (Boolean) -> Unit,
    captionsEnabled: Boolean = false,
    captionsEngine: CaptionsEngine = CaptionsEngine.AUTO,
    onSetCaptionsEnabled: (Boolean) -> Unit = {},
    onSetCaptionsEngine: (CaptionsEngine) -> Unit = {},
    engineFree: Boolean = BuildConfig.ENGINE_FREE,
    onSetTranscriptTapEnabled: (Boolean) -> Unit = {},
    recordings: List<org.evensteven.phone.data.RecordingFileEntry> = emptyList(),
    onDeleteRecording: (String) -> Unit = {},
    onShowFaq: () -> Unit,
    onShowPrivacyNotice: () -> Unit,
    showSipLogs: Boolean,
    onToggleSipLogs: () -> Unit
) {
    var showCaptionsEnginePicker by remember { mutableStateOf(false) }

    Spacer(Modifier.height(14.dp))
    HorizontalDivider()
    Spacer(Modifier.height(14.dp))

    SettingsSectionHeader(title = stringResource(R.string.appearance_section_title))
    Spacer(Modifier.height(8.dp))

    Text(
        text = stringResource(ShellR.string.theme_title),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(6.dp))

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val themes = listOf(
            ThemeMode.SYSTEM to ShellR.string.theme_system,
            ThemeMode.LIGHT to ShellR.string.theme_light,
            ThemeMode.DARK to ShellR.string.theme_dark,
            ThemeMode.OLED_BLACK to ShellR.string.theme_oled
        )
        themes.forEach { (mode, labelRes) ->
            FilterChip(
                selected = state.themeMode == mode,
                onClick = { onSetThemeMode(mode) },
                label = { Text(stringResource(labelRes)) }
            )
        }
    }

    Spacer(Modifier.height(10.dp))
    Text(
        text = stringResource(R.string.dialpad_skin_title),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(6.dp))

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val skins = listOf(
            DialpadSkin.MATERIAL_PILLS to R.string.dialpad_skin_pills,
            DialpadSkin.MINIMAL_FLAT to R.string.dialpad_skin_flat,
            DialpadSkin.CLASSIC_CIRCLES to R.string.dialpad_skin_circles,
            DialpadSkin.OUTLINE_OLED to R.string.dialpad_skin_outline
        )
        skins.forEach { (skin, labelRes) ->
            FilterChip(
                selected = state.dialpadSkin == skin,
                onClick = { onSetDialpadSkin(skin) },
                label = { Text(stringResource(labelRes)) }
            )
        }
    }

    if (state.showDynamicColor) {
        Spacer(Modifier.height(6.dp))
        SettingsSwitchRow(
            title = stringResource(R.string.dynamic_color_title),
            subtitle = stringResource(R.string.dynamic_color_subtitle),
            checked = state.dynamicColor,
            onCheckedChange = onSetDynamicColor,
            testTag = "settings_dynamic_color_switch"
        )
    }

    Spacer(Modifier.height(8.dp))

    SettingsSwitchRow(
        title = stringResource(R.string.custom_ringback_title),
        subtitle = stringResource(R.string.custom_ringback_subtitle),
        checked = state.customRingbackEnabled,
        onCheckedChange = onCustomRingbackToggled,
        testTag = "settings_custom_ringback_switch"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = onPickRingbackClick,
            modifier = Modifier.weight(1f)
        ) {
            Icon(Icons.Rounded.MusicNote, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = state.customRingbackName?.let {
                    stringResource(R.string.custom_ringback_pick, it)
                } ?: stringResource(R.string.custom_ringback_none),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (state.customRingbackHasPath) {
            TextButton(onClick = onResetRingback) {
                Text(stringResource(R.string.reset))
            }
        }
    }

    Spacer(Modifier.height(6.dp))

    OutlinedButton(
        onClick = onOpenAudioCodecs,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(Icons.Rounded.GraphicEq, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.audio_codecs_title))
    }

    Spacer(Modifier.height(6.dp))

    SettingsSwitchRow(
        title = stringResource(R.string.auto_start_title),
        subtitle = stringResource(R.string.auto_start_subtitle),
        checked = state.autoStartSipOnBoot,
        onCheckedChange = onSetAutoStartSip,
        testTag = "settings_auto_start_switch"
    )

    SettingsSwitchRow(
        title = stringResource(R.string.glyph_title),
        subtitle = stringResource(R.string.glyph_subtitle),
        checked = state.nothingGlyphEnabled,
        onCheckedChange = onSetGlyphEnabled,
        testTag = "settings_glyph_switch"
    )

    // Issue #60: persisted recording opt-in producer. Default off; per-call
    // recording additionally requires the in-call consent dialog.
    SettingsSwitchRow(
        title = stringResource(R.string.recording_title),
        subtitle = stringResource(R.string.recording_subtitle),
        checked = state.recordingConsentEnabled,
        onCheckedChange = onSetRecordingConsentEnabled,
        testTag = "settings_recording_switch"
    )

    // #834 live captions: persisted toggle, default off like recording consent.
    SettingsSwitchRow(
        title = stringResource(R.string.captions_title),
        subtitle = stringResource(R.string.captions_subtitle),
        checked = captionsEnabled,
        onCheckedChange = onSetCaptionsEnabled,
        testTag = "settings_captions_switch"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { showCaptionsEnginePicker = true }
            .testTag("settings_captions_engine_row")
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.captions_engine_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = stringResource(R.string.captions_engine_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    // NPU-transcript spike: developer toggle for the call-audio tap. Default
    // off; while off the tap performs no I/O at all (see TranscriptTap).
    SettingsSwitchRow(
        title = stringResource(R.string.transcript_tap_title),
        subtitle = stringResource(R.string.transcript_tap_subtitle),
        checked = state.transcriptTapEnabled,
        onCheckedChange = onSetTranscriptTapEnabled
    )

    RecordingsSettingsSection(recordings = recordings, onDeleteRecording = onDeleteRecording)

    Spacer(Modifier.height(10.dp))

    // Prominent FAQ, Privacy & Open-Source Stack Card
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable { onShowFaq() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.AutoMirrored.Rounded.HelpOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.faq_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "100% Telemetry Free • Zero GMS • Open-Source Stack",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    Spacer(Modifier.height(8.dp))

    PrivacyNoticeRow(onClick = onShowPrivacyNotice)

    Spacer(Modifier.height(8.dp))
    TextButton(onClick = onToggleSipLogs) {
        Text(if (showSipLogs) "SIP Log ▲" else "SIP Log ▼")
    }

    if (showCaptionsEnginePicker) {
        CaptionsEnginePickerDialog(
            current = captionsEngine,
            engineFree = engineFree,
            onSelect = { engine ->
                onSetCaptionsEngine(engine)
                showCaptionsEnginePicker = false
            },
            onDismiss = { showCaptionsEnginePicker = false }
        )
    }
}

/**
 * Settings entry for the in-app privacy notice. Reuses the existing
 * [R.string.privacy_policy] label (present in every supported locale); the
 * notice body itself is the English-source raw asset shown by
 * [PrivacyNoticeDialog].
 */
@Composable
internal fun PrivacyNoticeRow(onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Rounded.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.privacy_policy),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/**
 * Recordings list (issue #60 slice B): finished recordings in private
 * storage, newest first, with per-item delete behind a confirmation.
 * Listing runs off the main thread; names/sizes only reach the UI.
 */
@Composable
internal fun RecordingsSettingsSection(
    recordings: List<org.evensteven.phone.data.RecordingFileEntry>,
    onDeleteRecording: (String) -> Unit
) {
    if (recordings.isEmpty()) return
    val context = LocalContext.current
    var pendingDelete by remember { mutableStateOf<org.evensteven.phone.data.RecordingFileEntry?>(null) }
    Spacer(Modifier.height(10.dp))
    SettingsSectionHeader(title = stringResource(R.string.recordings_title))
    Spacer(Modifier.height(4.dp))
    Text(
        text = stringResource(R.string.recordings_subtitle),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    recordings.forEach { entry ->
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.recordings_size, entry.sizeBytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(
                onClick = { pendingDelete = entry },
                modifier = Modifier.semantics(mergeDescendants = true) {
                    contentDescription = context.getString(R.string.recordings_delete_for, entry.name)
                }
            ) {
                // Visible label stays the short "Delete"; TalkBack gets the
                // per-row name above so identical buttons are distinguishable.
                Text(stringResource(R.string.delete))
            }
        }
    }
    pendingDelete?.let { entry ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.recordings_delete_title)) },
            text = { Text(stringResource(R.string.recordings_delete_message, entry.name)) },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteRecording(entry.name)
                    pendingDelete = null
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

/**
 * Captions engine picker (#834, DESIGN-C 4.2). Lists AUTO, MOONSHINE,
 * MLKIT_BASIC and MLKIT_ADVANCED; entries this build cannot run are disabled
 * with the availability reason, ML Kit entries are hidden entirely in
 * engine-free builds, and the current selection is marked. Selecting an
 * available entry reports it through [onSelect]; [onDismiss] closes without
 * changing anything.
 */
@Composable
private fun CaptionsEnginePickerDialog(
    current: CaptionsEngine,
    engineFree: Boolean,
    onSelect: (CaptionsEngine) -> Unit,
    onDismiss: () -> Unit
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        title = { Text(stringResource(R.string.captions_engine_title)) },
        text = {
            Column {
                CaptionsEngine.entries.forEach { engine ->
                    val mlKit =
                        engine == CaptionsEngine.MLKIT_BASIC || engine == CaptionsEngine.MLKIT_ADVANCED
                    // engine-free builds carry no Google deps: never offer ML Kit.
                    if (engineFree && mlKit) return@forEach
                    val verdict = CaptionsEngineAvailability.verdict(
                        engine,
                        engineFree,
                        moonshineBundled = moonshineEngineBundled(),
                    )
                    val available = verdict is CaptionsEngineVerdict.Available
                    val engineLabelText =
                        if (engine == CaptionsEngine.AUTO) {
                            stringResource(R.string.captions_engine_auto)
                        } else {
                            engine.name
                        }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                when (engine) {
                                    CaptionsEngine.AUTO ->
                                        Modifier.clickable(enabled = available) { onSelect(engine) }
                                            .testTag("settings_captions_row_auto")
                                            .semantics { contentDescription = engineLabelText }
                                    CaptionsEngine.MOONSHINE ->
                                        Modifier.clickable(enabled = available) { onSelect(engine) }
                                            .testTag("settings_captions_row_moonshine")
                                            .semantics { contentDescription = engineLabelText }
                                    CaptionsEngine.MLKIT_BASIC ->
                                        Modifier.clickable(enabled = available) { onSelect(engine) }
                                            .testTag("settings_captions_row_mlkit_basic")
                                            .semantics { contentDescription = engineLabelText }
                                    CaptionsEngine.MLKIT_ADVANCED ->
                                        Modifier.clickable(enabled = available) { onSelect(engine) }
                                            .testTag("settings_captions_row_mlkit_advanced")
                                            .semantics { contentDescription = engineLabelText }
                                }
                            )
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = current == engine,
                            onClick = null,
                            enabled = available,
                            modifier =
                            when (engine) {
                                CaptionsEngine.AUTO -> Modifier.testTag("settings_captions_radio_auto")
                                CaptionsEngine.MOONSHINE -> Modifier.testTag("settings_captions_radio_moonshine")
                                CaptionsEngine.MLKIT_BASIC -> Modifier.testTag("settings_captions_radio_mlkit_basic")
                                CaptionsEngine.MLKIT_ADVANCED -> Modifier.testTag("settings_captions_radio_mlkit_advanced")
                            }
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = engineLabelText,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium
                            )
                            if (!available) {
                                Text(
                                    text = stringResource(R.string.captions_engine_unavailable),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("settings_captions_picker_cancel")
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}


