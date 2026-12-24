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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.R
import org.evensteven.shell.ui.R as ShellR
import org.evensteven.phone.data.CaptionsEngineAvailability
import org.evensteven.phone.data.CaptionsEngineFacts
import org.evensteven.phone.data.CaptionsEngineVerdict
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.CaptionsEngine
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.ui.seam.MoonshineBundledFlag
import org.evensteven.phone.service.MlKitModeAvailability
import org.evensteven.phone.service.mlKitModeAvailability
import org.evensteven.phone.service.CaptionCapability
import org.evensteven.phone.service.CaptionModelPack
import org.evensteven.phone.service.captionCapabilityFacts
import org.evensteven.phone.service.captionmodel.CaptionModelPacks
import org.evensteven.phone.service.captionmodel.CaptionModelProvisioner
import org.evensteven.phone.service.nemotron.NemotronModelFiles
import org.evensteven.phone.service.nemotronEngineBundled
import org.evensteven.phone.service.moonshineModelPresent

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
    simLabels: List<String> = emptyList(), // #834: shown as "not available" under captions
    captionsEngine: CaptionsEngine = CaptionsEngine.AUTO,
    onSetCaptionsEnabled: (Boolean) -> Unit = {},
    captionSpeed: CaptionSpeed = CaptionSpeed.UNKNOWN,
    /** Stored Nemotron verdict gate (#834, Task A): true only for a Nemotron-keyed record. */
    captionOneSideTooSlow: Boolean = false,
    slowPhoneCaptions: SlowPhoneCaptions = SlowPhoneCaptions.ASK,
    pendingNearAudio: Int = 0,
    onSetCaptionsEngine: (CaptionsEngine) -> Unit = {},
    onSetSlowPhoneCaptions: (SlowPhoneCaptions) -> Unit = {},
    onDeleteSavedNearAudio: () -> Unit = {},
    onCheckCaptionSpeed: (() -> Unit)? = null,
    engineFree: Boolean = BuildConfig.ENGINE_FREE,
    mlkitEngine: Boolean = BuildConfig.MLKIT_ENGINE,
    onSetTranscriptTapEnabled: (Boolean) -> Unit = {},
    recordings: List<org.evensteven.phone.data.RecordingFileEntry> = emptyList(),
    onDeleteRecording: (String) -> Unit = {},
    onShowFaq: () -> Unit,
    onShowPrivacyNotice: () -> Unit,
    onShowReportProblem: () -> Unit = {},
    showSipLogs: Boolean,
    onToggleSipLogs: () -> Unit,
    moonshineFlag: MoonshineBundledFlag
) {
    var showCaptionsEnginePicker by remember { mutableStateOf(false) }

    val context = LocalContext.current
    var mlkitRuntime by remember { mutableStateOf<MlKitModeAvailability?>(null) }
    var moonshineRuntimePresent by remember { mutableStateOf<Boolean?>(null) }
    var nemotronRuntimePresent by remember { mutableStateOf<Boolean?>(null) }
    // The one pack settings may offer to download (#834): the capability choice.
    val chosenPack = CaptionCapability.choose(
        captionCapabilityFacts(
            context = context,
            nemotronEngineBundled = nemotronEngineBundled(),
            moonshineEngineBundled = moonshineFlag.moonshineEngineBundled(),
            storedSpeed = captionSpeed,
            nemotronTooSlowForOneSide = captionOneSideTooSlow,
        ),
    )
    var showCaptionsConsent by remember { mutableStateOf(false) }
    var downloadFromPicker by remember { mutableStateOf(false) }
    val modelDownload by CaptionModelProvisioner.state.collectAsState()
    // The model can arrive or be deleted while settings is open.
    LaunchedEffect(modelDownload is CaptionModelProvisioner.State.Running) {
        moonshineRuntimePresent = withContext(Dispatchers.IO) { moonshineModelPresent(context) }
        nemotronRuntimePresent = withContext(Dispatchers.IO) {
            NemotronModelFiles(context.filesDir).present()
        }
    }
    LaunchedEffect(showCaptionsEnginePicker) {
        if (showCaptionsEnginePicker) {
            // Honest device facts only while the picker is open. checkStatus is
            // a blocking SDK call: the IO dispatcher, never the UI thread.
            if (mlkitEngine) mlkitRuntime = withContext(Dispatchers.IO) { mlKitModeAvailability() }
        }
    }
    val engineFacts =
        captionsEngineFacts(
            engineFree,
            mlkitEngine,
            mlkitRuntime,
            moonshineRuntimePresent,
            moonshineFlag,
            nemotronRuntimePresent,
        )
    // Captions cannot run yet and the chosen pack only misses its model. The
    // Moonshine branch is the existing engine-facts check; for Nemotron the
    // AUTO, MOONSHINE and NEMOTRON selections are the ones that may need its pack.
    val captionsNeedDownload = when (chosenPack) {
        CaptionModelPack.MOONSHINE -> (when (captionsEngine) {
            CaptionsEngine.AUTO ->
                CaptionsEngineAvailability.resolveAuto(engineFacts) == CaptionsEngine.AUTO
            else -> captionsEngine == CaptionsEngine.MOONSHINE
        } && CaptionsEngineAvailability.verdict(CaptionsEngine.MOONSHINE, engineFacts) ==
            CaptionsEngineVerdict.NeedsProvisioning)
        CaptionModelPack.NEMOTRON ->
            (captionsEngine == CaptionsEngine.AUTO ||
                captionsEngine == CaptionsEngine.MOONSHINE ||
                captionsEngine == CaptionsEngine.NEMOTRON) &&
                nemotronRuntimePresent != true
        CaptionModelPack.NONE -> false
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
        // On asks first; off is always immediate.
        onCheckedChange = { on -> if (on) showCaptionsConsent = true else onSetCaptionsEnabled(false) },
        testTag = "settings_captions_switch"
    )
    Text(
        text = stringResource(R.string.captions_experimental),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("settings_captions_experimental")
    )
    CaptionsDownloadStatus(
        state = modelDownload,
        onCancel = CaptionModelProvisioner::cancel,
        onRetry = {
            (modelDownload as? CaptionModelProvisioner.State.Failed)?.let { failed ->
                CaptionModelProvisioner.start(context, failed.pack)
            }
        },
    )
    // The other pack is never offered for download, only for freeing space.
    val otherPack = CaptionModelPacks.other(chosenPack)
    if (otherPack != null &&
        CaptionModelProvisioner.modelDir(context, otherPack).isDirectory &&
        CaptionModelProvisioner.canDelete(otherPack)
    ) {
        DeleteOtherCaptionsModelButton(captionPackName(otherPack)) {
            CaptionModelProvisioner.delete(context, otherPack)
        }
    }
    CaptionsSimLineRows(simLabels)
    // Waiting audio stays deletable after captions are switched off.
    if (captionsEnabled || pendingNearAudio > 0) {
        SlowPhoneCaptionsSettings(
            speed = captionSpeed,
            choice = slowPhoneCaptions,
            pendingAudio = pendingNearAudio,
            onChoose = onSetSlowPhoneCaptions,
            onDeleteSavedAudio = onDeleteSavedNearAudio,
            onCheckAgain = onCheckCaptionSpeed,
        )
    }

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
            // #834 honesty (DESIGN-C 4.2): the row itself reports the real
            // state - resolved AUTO target or why the choice is unavailable -
            // instead of silently showing a selectable-looking engine.
            captionsEngineStatusText(captionsEngine, engineFacts)?.let { status ->
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    // NPU-transcript spike: developer toggle for the call-audio tap. Default
    // off; while off the tap performs no I/O at all (see TranscriptTap).
    // #984: developer toggle, debug/lab builds only. A build that already has
    // it on keeps the row so it can be switched off.
    if (showDeveloperToggle(BuildConfig.DEBUG, state.transcriptTapEnabled)) {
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

    if (showCaptionsConsent) {
        CaptionsConsentDialog(
            downloadNeeded = captionsNeedDownload || downloadFromPicker,
            pack = chosenPack,
            onConfirm = {
                onSetCaptionsEnabled(true)
                if (captionsNeedDownload || downloadFromPicker) {
                    CaptionModelProvisioner.start(
                        context,
                        if (chosenPack == CaptionModelPack.NONE) CaptionModelPack.MOONSHINE else chosenPack,
                    )
                }
                showCaptionsConsent = false
                downloadFromPicker = false
            },
            onDismiss = {
                showCaptionsConsent = false
                downloadFromPicker = false
            },
        )
    }

    if (showCaptionsEnginePicker) {
        CaptionsEnginePickerDialog(
            current = captionsEngine,
            facts = engineFacts,
            onSelect = { engine ->
                onSetCaptionsEngine(engine)
                showCaptionsEnginePicker = false
            },
            onDismiss = { showCaptionsEnginePicker = false },
            onProvisionEngine = { engine ->
                if (engine == CaptionsEngine.MOONSHINE && chosenPack != CaptionModelPack.NONE) {
                    // Captions may be on from a build without an engine, so the
                    // model never arrives without the consent dialog.
                    downloadFromPicker = true
                    showCaptionsConsent = true
                    showCaptionsEnginePicker = false
                }
            },
            onDeleteModel = {
                // Delete is refused while an engine leases the model; only
                // clear the UI state when the files really went.
                if (CaptionModelProvisioner.delete(context, CaptionModelPack.MOONSHINE)) {
                    moonshineRuntimePresent = false
                    showCaptionsEnginePicker = false
                }
            },
            modelDeletable = CaptionModelProvisioner.modelDir(context, CaptionModelPack.MOONSHINE).isDirectory &&
                CaptionModelProvisioner.canDelete(CaptionModelPack.MOONSHINE),
            pack = chosenPack,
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

/**
 * Captions engine picker (#834, DESIGN-C 4.2). Lists AUTO, MOONSHINE,
 * MLKIT_BASIC and MLKIT_ADVANCED; entries this build cannot run are disabled
 * and say why, engine-free builds never offer ML Kit except a persisted value
 * (shown disabled as "ML Kit not available in this build"), and only an
 * engine that can actually run is ever marked selected. Selecting an
 * available entry reports it through [onSelect]; [onDismiss] closes without
 * changing anything.
 */
@Composable
private fun CaptionsEnginePickerDialog(
    current: CaptionsEngine,
    facts: CaptionsEngineFacts,
    onSelect: (CaptionsEngine) -> Unit,
    onDismiss: () -> Unit,
    onProvisionEngine: ((CaptionsEngine) -> Unit)? = null,
    onDeleteModel: () -> Unit = {},
    modelDeletable: Boolean = false,
    pack: CaptionModelPack = CaptionModelPack.MOONSHINE,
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
                    // engine-free builds carry no Google deps: ML Kit is never
                    // offered, except the persisted value itself, shown
                    // disabled so a stored choice is never silently hidden.
                    if (facts.engineFree && mlKit && current != engine) return@forEach
                    val verdict = CaptionsEngineAvailability.verdict(engine, facts)
                    val available = verdict is CaptionsEngineVerdict.Available
                    val needsProvisioning = verdict is CaptionsEngineVerdict.NeedsProvisioning
                    val engineLabelText = captionsEngineLabel(engine)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = available) { onSelect(engine) }
                            .testTag(captionsEngineRowTag(engine))
                            .semantics { contentDescription = engineLabelText }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            // Honest selection: an engine that cannot run is
                            // never marked selected (DESIGN-C 4.2).
                            selected = current == engine && (available || engine == CaptionsEngine.AUTO),
                            onClick = null,
                            enabled = available,
                            modifier = Modifier.testTag(captionsEngineRadioTag(engine))
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = engineLabelText,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium
                            )
                            when (verdict) {
                                is CaptionsEngineVerdict.Unavailable -> Text(
                                    text = if (mlKit && facts.engineFree) {
                                        stringResource(R.string.captions_engine_mlkit_unavailable)
                                    } else {
                                        stringResource(R.string.captions_engine_unavailable)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                CaptionsEngineVerdict.NeedsProvisioning -> {
                                    Text(
                                        text = if (engine == CaptionsEngine.MOONSHINE && pack == CaptionModelPack.MOONSHINE) {
                                            stringResource(R.string.captions_download_size, CAPTIONS_MODEL_MB)
                                        } else if (engine == CaptionsEngine.MOONSHINE) {
                                            stringResource(R.string.captions_download_size_pack, captionsPackMb(pack))
                                        } else {
                                            stringResource(R.string.captions_engine_download_needed)
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    // The chosen pack only (#834): the mobile-data warning
                                    // and (for Nemotron) its licence notice sit next to
                                    // its download button.
                                    if (engine == CaptionsEngine.MOONSHINE && pack != CaptionModelPack.NONE) {
                                        Text(
                                            text = stringResource(R.string.captions_download_mobile_data),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        if (pack == CaptionModelPack.NEMOTRON) {
                                            Text(
                                                text = stringResource(R.string.captions_model_notice_nemotron),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    // Provisioning lives in settings only, never mid-call.
                                    TextButton(
                                        onClick = { onProvisionEngine?.invoke(engine) },
                                        enabled = onProvisionEngine != null,
                                        modifier = Modifier.testTag("settings_captions_download_model")
                                    ) {
                                        Text(stringResource(R.string.captions_engine_download_model))
                                    }
                                    // A cancelled download leaves files behind too.
                                    if (engine == CaptionsEngine.MOONSHINE && modelDeletable) {
                                        DeleteCaptionsModelButton(onDeleteModel)
                                    }
                                }
                                CaptionsEngineVerdict.Available ->
                                    if (engine == CaptionsEngine.MOONSHINE && modelDeletable) {
                                        DeleteCaptionsModelButton(onDeleteModel)
                                    }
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

/** User-facing engine name; proper nouns stay identical in every locale. */
@Composable
private fun captionsEngineLabel(engine: CaptionsEngine): String = when (engine) {
    CaptionsEngine.AUTO -> stringResource(R.string.captions_engine_auto)
    CaptionsEngine.MOONSHINE -> stringResource(R.string.captions_engine_moonshine)
    CaptionsEngine.NEMOTRON -> stringResource(R.string.captions_engine_nemotron)
    CaptionsEngine.MLKIT_BASIC -> stringResource(R.string.captions_engine_mlkit_basic)
    CaptionsEngine.MLKIT_ADVANCED -> stringResource(R.string.captions_engine_mlkit_advanced)
}

private fun captionsEngineRowTag(engine: CaptionsEngine): String = when (engine) {
    CaptionsEngine.AUTO -> "settings_captions_row_auto"
    CaptionsEngine.MOONSHINE -> "settings_captions_row_moonshine"
    CaptionsEngine.NEMOTRON -> "settings_captions_row_nemotron"
    CaptionsEngine.MLKIT_BASIC -> "settings_captions_row_mlkit_basic"
    CaptionsEngine.MLKIT_ADVANCED -> "settings_captions_row_mlkit_advanced"
}

private fun captionsEngineRadioTag(engine: CaptionsEngine): String = when (engine) {
    CaptionsEngine.AUTO -> "settings_captions_radio_auto"
    CaptionsEngine.MOONSHINE -> "settings_captions_radio_moonshine"
    CaptionsEngine.NEMOTRON -> "settings_captions_radio_nemotron"
    CaptionsEngine.MLKIT_BASIC -> "settings_captions_radio_mlkit_basic"
    CaptionsEngine.MLKIT_ADVANCED -> "settings_captions_radio_mlkit_advanced"
}

/**
 * One-line engine status for the settings row (#834): the resolved AUTO target
 * or the reason the current choice cannot run. Null when the current choice is
 * available and needs no explanation.
 */
@Composable
private fun captionsEngineStatusText(
    current: CaptionsEngine,
    facts: CaptionsEngineFacts,
): String? {
    val resolved =
        if (current == CaptionsEngine.AUTO) {
            CaptionsEngineAvailability.resolveAuto(facts)
        } else {
            current
        }
    if (resolved == CaptionsEngine.AUTO) {
        // Nothing can run now. A missing model is something the user can fix.
        val moonshine = CaptionsEngineAvailability.verdict(CaptionsEngine.MOONSHINE, facts)
        return if (moonshine == CaptionsEngineVerdict.NeedsProvisioning) {
            stringResource(R.string.captions_engine_download_needed)
        } else {
            stringResource(R.string.captions_engine_none_available)
        }
    }
    return when (
        CaptionsEngineAvailability.verdict(resolved, facts)
    ) {
        is CaptionsEngineVerdict.Unavailable ->
            if (current == CaptionsEngine.AUTO) {
                stringResource(R.string.captions_engine_none_available)
            } else if (current.isMlKit() && facts.engineFree) {
                stringResource(R.string.captions_engine_mlkit_unavailable)
            } else {
                stringResource(R.string.captions_engine_unavailable)
            }
        CaptionsEngineVerdict.NeedsProvisioning ->
            stringResource(R.string.captions_engine_download_needed)
        CaptionsEngineVerdict.Available ->
            if (current == CaptionsEngine.AUTO) {
                // #984: AUTO never reads "Automatic: Automatic". A bare AUTO
                // resolution shows the plain label; only a concrete engine
                // keeps the "Automatic: <engine>" prefix.
                if (resolved == CaptionsEngine.AUTO) {
                    stringResource(R.string.captions_engine_auto)
                } else {
                    stringResource(R.string.captions_engine_auto_resolved, captionsEngineLabel(resolved))
                }
            } else {
                null
            }
    }
}

/**
 * Build facts plus whatever device facts the picker probe returned. Null
 * runtime values fall back to the legacy build-flag view (unchanged UI until
 * the probe answers).
 */
private fun captionsEngineFacts(
    engineFree: Boolean,
    mlkitEngine: Boolean,
    mlkitRuntime: MlKitModeAvailability?,
    moonshineRuntimePresent: Boolean?,
    moonshineFlag: MoonshineBundledFlag,
    nemotronRuntimePresent: Boolean? = null,
): CaptionsEngineFacts {
    val legacy = CaptionsEngineAvailability.facts(
        engineFree = engineFree,
        moonshineBundled = moonshineFlag.moonshineEngineBundled(),
        mlkitBundled = mlkitEngine,
        nemotronBundled = nemotronEngineBundled(),
    )
    return legacy.copy(
        moonshineModelPresent = moonshineRuntimePresent ?: legacy.moonshineModelPresent,
        nemotronModelPresent = nemotronRuntimePresent ?: legacy.nemotronModelPresent,
        mlkitAdvancedStatus = mlkitRuntime?.advanced ?: legacy.mlkitAdvancedStatus,
        mlkitBasicStatus = mlkitRuntime?.basic ?: legacy.mlkitBasicStatus,
    )
}

private fun CaptionsEngine.isMlKit(): Boolean =
    this == CaptionsEngine.MLKIT_BASIC || this == CaptionsEngine.MLKIT_ADVANCED

/** #984: developer-only switches are hidden from release builds. */
internal fun showDeveloperToggle(debugBuild: Boolean, alreadyOn: Boolean): Boolean =
    debugBuild || alreadyOn
