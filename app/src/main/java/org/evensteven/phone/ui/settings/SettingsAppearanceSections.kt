package org.evensteven.phone.ui.settings

import android.os.Build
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Voicemail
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.R
import org.evensteven.shell.ui.R as ShellR
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.NothingDeviceRule
import org.evensteven.phone.service.npucaption.CaptionBackend
import org.evensteven.phone.service.npucaption.NpuCaptionConsent
import org.evensteven.phone.service.npucaption.NpuCaptionModel
import org.evensteven.phone.service.npucaption.NpuModelPack
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.evensteven.phone.service.npucaption.NpuModelProvisioner

/**
 * Strict call-routing block. Inputs are only the four values this block renders;
 * [onForceEmergencyToggled] is the sheet-level event (enable applies immediately,
 * disable is intercepted by the sheet to show the emergency confirmation dialog).
 * [emergencyAllowUnencrypted] and [emergencyAllowPathSkip] are display-only
 * state for the advanced emergency dialog; the dialog owns editing.
 */
internal data class RoutingSectionState(
    val forceEmergencyViaSim: Boolean,
    val listTapBehavior: ListTapBehavior,
    val dialpadCallButtonMode: DialpadCallButtonMode,
    val openDialpadOnStart: Boolean,
    val emergencyAllowUnencrypted: Boolean = true,
    val emergencyAllowPathSkip: Boolean = true
)

@Composable
internal fun RoutingSettingsSection(
    state: RoutingSectionState,
    onForceEmergencyToggled: (Boolean) -> Unit,
    onSetListTapBehavior: (ListTapBehavior) -> Unit,
    onSetDialpadCallButtonMode: (DialpadCallButtonMode) -> Unit,
    onSetOpenDialpadOnStart: (Boolean) -> Unit,
    onEmergencyAdvancedClick: () -> Unit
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

    OutlinedButton(
        onClick = onEmergencyAdvancedClick,
        modifier = Modifier.testTag("settings_routing_emergency_advanced_button")
    ) {
        Text(stringResource(R.string.emergency_advanced))
    }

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
                .fillMaxWidth().heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .selectable(
                    selected = state.listTapBehavior == behavior,
                    role = Role.RadioButton,
                    onClick = { onSetListTapBehavior(behavior) }
                )
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = state.listTapBehavior == behavior,
                onClick = null, modifier = Modifier.padding(12.dp)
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
                .fillMaxWidth().heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .selectable(
                    selected = state.dialpadCallButtonMode == mode,
                    role = Role.RadioButton,
                    onClick = { onSetDialpadCallButtonMode(mode) }
                )
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = state.dialpadCallButtonMode == mode,
                onClick = null, modifier = Modifier.padding(12.dp)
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
 * (Build.VERSION_CODES.S+); below it the row is greyed and explains itself.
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

// Issue #1332: only Nothing phones have Glyph lights.
private fun isNothingPhone(): Boolean =
    NothingDeviceRule.isNothingDevice(Build.MANUFACTURER, Build.BRAND)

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
    simLabels: List<String> = emptyList(), // #834: shown as "not available" under captions
    onSetCaptionsEnabled: (Boolean) -> Unit = {},
    slowPhoneCaptions: SlowPhoneCaptions = SlowPhoneCaptions.ASK,
    onSetSlowPhoneCaptions: (SlowPhoneCaptions) -> Unit = {},
    onSetTranscriptTapEnabled: (Boolean) -> Unit = {},
    recordings: List<org.evensteven.phone.data.RecordingFileEntry> = emptyList(),
    onDeleteRecording: (String) -> Unit = {},
    onShowFaq: () -> Unit,
    onShowPrivacyNotice: () -> Unit,
    onShowReportProblem: () -> Unit = {},
    showSipLogs: Boolean,
    onToggleSipLogs: () -> Unit,
    /**
     * #834 NPU gate: live captions only on phones with a supported NPU.
     * A non-null [captionsSupported] lambda (tests) is a known verdict;
     * without one [captionsSupportState] decides, so an open settings
     * page follows the hardware check when it lands.
     */
    captionsSupported: (() -> Boolean)? = null,
    npuBlock: (@Composable () -> Unit)? = null,
    captionsSupportState: StateFlow<LiveCaptionsSupport.State> = LiveCaptionsSupport.state,
    npuPack: NpuModelPack = NpuModelPacks.selected()
) {
    val context = LocalContext.current
    // Issue #1332: the Glyph row is meaningless (and misleading) on
    // phones without Glyph lights, so only offer it on Nothing hardware.
    val showGlyphSetting = remember { isNothingPhone() }
    val liveSupportState by captionsSupportState.collectAsState()
    val captionsSupportedNow =
        captionsSupported?.invoke() ?: (liveSupportState == LiveCaptionsSupport.State.SUPPORTED)
    var showCaptionsConsent by remember { mutableStateOf(false) }
    val npuDownload by NpuModelProvisioner.state.collectAsState()
    val npuRemovals by NpuModelProvisioner.removals.collectAsState()
    val settingsScope = rememberCoroutineScope()
    var showNpuLicence by remember { mutableStateOf(false) }
    var npuLicenceText by remember { mutableStateOf("") }
    var npuStaged by remember { mutableStateOf(false) }
    var npuAcceptanceRecorded by remember { mutableStateOf(false) }
    var npuAgreed by remember { mutableStateOf(false) }
    // Off the main thread: staged files and the acceptance record are disk reads.
    LaunchedEffect(captionsSupportedNow, npuDownload, npuRemovals) {
        // Ready means loadable: staged files plus acceptance when
        // the licence needs it (NpuCaptionModel.mayLoad).
        npuStaged = withContext(Dispatchers.IO) {
            NpuCaptionModel.mayLoad(context, npuPack)
        }
        npuAgreed = withContext(Dispatchers.IO) {
            NpuCaptionModel.acceptanceRecorded(context, npuPack)
        }
        npuAcceptanceRecorded = !npuPack.licence.needsAcceptance || npuAgreed
    }
    LaunchedEffect(showNpuLicence) {
        if (showNpuLicence && npuLicenceText.isEmpty()) {
            npuLicenceText = withContext(Dispatchers.IO) {
                runCatching { NpuCaptionModel.licenceText(context, npuPack) }.getOrDefault("")
            }
        }
    }
    val npuDownloadNeeded = !npuStaged
    val askForNpuDownload = {
        if (npuPack.licence.needsAcceptance && !npuAcceptanceRecorded) {
            showNpuLicence = true
        } else {
            showCaptionsConsent = true
        }
    }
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
    } else {
        Spacer(Modifier.height(6.dp))
        DynamicColorUnavailableRow()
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

    if (showGlyphSetting) {
        SettingsSwitchRow(
            title = stringResource(R.string.glyph_title),
            subtitle = stringResource(R.string.glyph_subtitle),
            checked = state.nothingGlyphEnabled,
            onCheckedChange = onSetGlyphEnabled,
            testTag = "settings_glyph_switch"
        )
    }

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
    if (captionsSupportedNow) {
        SettingsSwitchRow(
            title = stringResource(R.string.captions_title),
            // The CPU route keeps the text only on request.
            subtitle = stringResource(
                if (npuPack.backend == CaptionBackend.CPU) R.string.captions_cpu_subtitle
                else R.string.captions_subtitle,
            ),
            checked = captionsEnabled,
            // On asks first (licence screen first when the pack needs
            // acceptance); off is always immediate.
            onCheckedChange = { on ->
                if (!on) {
                    onSetCaptionsEnabled(false)
                } else if (npuDownloadNeeded && npuPack.licence.needsAcceptance && !npuAcceptanceRecorded) {
                    showNpuLicence = true
                } else {
                    showCaptionsConsent = true
                }
            },
            testTag = "settings_captions_switch"
        )
        Text(
            text = stringResource(R.string.captions_experimental),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("settings_captions_experimental")
        )
        NpuCaptionDownloadStatus(
            state = npuDownload,
            onCancel = { NpuModelProvisioner.cancel() },
            onRetry = {
                if (NpuCaptionConsent.mayResume(captionsEnabled, npuAgreed)) {
                    NpuModelProvisioner.start(context, npuPack.id)
                } else {
                    askForNpuDownload()
                }
            },
        )
        if (npuDownloadNeeded && npuDownload is NpuModelProvisioner.State.Idle) {
            TextButton(
                onClick = askForNpuDownload,
                modifier = Modifier.testTag("settings_npu_download_model"),
            ) { Text(stringResource(R.string.captions_engine_download_model)) }
        }
        CaptionsSimLineRows(simLabels)
        // The old Moonshine model stays removable on every phone that has it.
        CaptionsOldMoonshineModelRow()
        if (captionsEnabled) {
            SlowPhoneCaptionsSettings(choice = slowPhoneCaptions, onChoose = onSetSlowPhoneCaptions)
        }
    } else {
        CaptionsUnavailableSettings()
    }

    npuBlock?.invoke()

    // NPU-transcript spike: developer toggle for the call-audio tap. Default
    // off; while off the tap performs no I/O at all (see TranscriptTap).
    // #984: developer toggle, debug/lab builds only. Release builds ignore a
    // saved "on" (SettingsRepository), so they need no row to switch it off.
    if (BuildConfig.DEBUG) {
        SettingsSwitchRow(
            title = stringResource(R.string.transcript_tap_title),
            subtitle = stringResource(R.string.transcript_tap_subtitle),
            checked = state.transcriptTapEnabled,
            onCheckedChange = onSetTranscriptTapEnabled,
            testTag = "settings_transcript_tap_switch"
        )
    }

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

    ReportProblemRow(onClick = onShowReportProblem)

    Spacer(Modifier.height(8.dp))
    TextButton(onClick = onToggleSipLogs) {
        Text(if (showSipLogs) "SIP Log ▲" else "SIP Log ▼")
    }

    if (captionsSupportedNow && showCaptionsConsent) {
        CaptionsConsentDialog(
            npuPack = npuPack.takeIf { npuDownloadNeeded },
            cpuRoute = npuPack.backend == CaptionBackend.CPU,
            onConfirm = {
                onSetCaptionsEnabled(true)
                // Agreement (licence screen when needed, this dialog
                // otherwise) is recorded first, then the download -
                // off the main thread, never before the confirm.
                if (npuDownloadNeeded) {
                    settingsScope.launch(Dispatchers.IO) {
                        NpuCaptionConsent.agreeAndDownload(context, npuPack)
                    }
                }
                showCaptionsConsent = false
            },
            onDismiss = { showCaptionsConsent = false },
        )
    }

    if (captionsSupportedNow && showNpuLicence) {
        NpuLicenceScreen(
            pack = npuPack,
            licenceText = npuLicenceText,
            onAgree = {
                // The captions consent stays its own step next; the
                // download starts only on that confirm, through
                // NpuCaptionConsent, which records this agreement first.
                showNpuLicence = false
                showCaptionsConsent = true
            },
            onNoThanks = { showNpuLicence = false },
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

/** Issue #1471: Settings -> Visual voicemail. */
@Composable
internal fun VisualVoicemailRow(onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .testTag("settings_visual_voicemail")
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Rounded.Voicemail,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.vvm_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/**
 * Issue #828: Settings -> Report a problem.
 */
@Composable
internal fun ReportProblemRow(onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .testTag("settings_report_problem_row"),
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
            Text(
                text = stringResource(R.string.report_title),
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
