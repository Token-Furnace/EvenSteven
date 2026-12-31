package org.evensteven.phone.ui.settings

import org.evensteven.phone.report.StoppedCall
import org.evensteven.phone.telecom.homeCountry
import androidx.compose.runtime.saveable.rememberSaveable
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.StateFlow
import org.evensteven.feature.FeatureAction
import org.evensteven.feature.FeatureReadModel
import org.evensteven.feature.OptionalFeature
import org.evensteven.phone.labcontrol.LabSettingsBlock
import org.evensteven.phone.labcontrol.RegisterLabHost
import org.evensteven.phone.R
import org.evensteven.phone.data.AppSettings
import org.evensteven.phone.data.PhoneBlockKeyStore
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.model.ContactListStyle
import org.evensteven.phone.ui.settings.SettingsContactsRecentsSection
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.GroupRepeatCalls
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.ui.MainPermissionDecisions
import org.evensteven.phone.ui.RoleRefusedCard
import org.evensteven.phone.ui.messages.SmsRoleRefusalFeedback
import org.evensteven.phone.ui.messages.smsRoleRefusalIsVisible
import org.evensteven.phone.network.EmbeddedTailscaleState
import org.evensteven.phone.network.EmbeddedTailscaleStatus
import org.evensteven.phone.network.TailscaleStatus
import org.evensteven.phone.push.PushDistributorInfo
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice
import org.evensteven.phone.push.WebPushCrypto
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.PhoneBlockClient
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.ui.ring.RingTone
import org.evensteven.phone.service.SipEngineSettingsState
import org.evensteven.phone.ui.seam.CanUseFullScreenIntent
import org.evensteven.phone.ui.seam.ForegroundServiceStarter
import org.evensteven.phone.ui.seam.shouldShowFsiExplainer
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam
import org.evensteven.phone.ui.seam.BackupSeam
import org.evensteven.phone.ui.seam.CallCoordinatorSeam
import org.evensteven.phone.ui.seam.ProviderMessagesSeam
import org.evensteven.phone.ui.seam.PushUiSeam
import org.evensteven.phone.ui.seam.RingSettingsSeam
import org.evensteven.phone.ui.seam.SeamPushRuntimeState
import org.evensteven.phone.ui.seam.SettingsSeam
import org.evensteven.phone.ui.seam.SipAccountSeam
import org.evensteven.phone.ui.seam.SpamListsSeam
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.ui.sms.SmsRoleAction
import org.evensteven.phone.telecom.ScreeningRoleAction

/**
 * Settings sheet entry point (signature preserved for callers).
 *
 * This file is now only the wiring shell: it owns sheet/dialog visibility
 * state, platform launchers (battery-optimization refresh, ringback picker),
 * repository/runtime adapters, and LazyColumn assembly with the original
 * keys/contentTypes. Section UI lives in sibling files with narrow
 * immutable inputs/events:
 * - [SimSectionHeader]/[SimLineCard]/[SipSectionHeader]/[SipAccountCard] (SettingsLinesSections.kt)
 * - [DefaultDialerBanner]/[BatteryOptimizationBanner]/[TailscaleSettingsCard]/[PushSettingsCard] (SettingsNetworkSections.kt)
 * - [RoutingSettingsSection]/[AppearanceSettingsSection] (SettingsAppearanceSections.kt)
 * - [CallScreeningBanner] (SettingsNetworkSections.kt), [ScreeningSettingsSection] (SettingsScreeningSections.kt)
 *   Theme choice is shared with the shell through the existing
 *   onSetThemeMode -> SettingsRepository -> ShellPreferences path and
 *   shell-ui theme strings; no shell edits required.
 * - Dialogs in SettingsDialogs.kt / SettingsAccountDialogs.kt.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinesAndSettingsSheet(
    simInventory: SimInventory,
    sipAccounts: List<SipAccount>,
    statuses: Map<String, AccountStatus>,
    sipLogsFlow: StateFlow<List<String>>,
    sipLoggingEnabledFlow: StateFlow<Boolean>,
    onSetSipLoggingEnabled: (Boolean) -> Unit,
    onClearSipLogs: () -> Unit,
    sipEngineSettingsFlow: StateFlow<SipEngineSettingsState>,
    onRequestSipEngine: (SipEngineKind) -> Unit,
    tailscaleStatus: TailscaleStatus,
    embeddedTailscaleStatus: EmbeddedTailscaleStatus,
    currentTailscaleAuthKey: String,
    onRefreshTailscale: () -> Unit,
    onOpenTailscale: () -> Unit,
    onToggleEmbeddedTailscale: (Boolean) -> Unit,
    onOpenEmbeddedTailscaleLogin: () -> Unit,
    onAskNewSignInAddress: () -> Unit,
    onConfigureEmbeddedTailscale: (hostname: String, authKey: String, controlUrl: String) -> Unit,
    onLogoutEmbeddedTailscale: () -> Unit,
    settings: AppSettings,
    isDefaultDialer: Boolean,
    onRequestDefaultDialer: () -> Unit,
    roleRefused: Boolean = false,
    roleRefusedResult: String = "",
    dismissRoleRefused: Boolean = false,
    onDismissRoleRefused: () -> Unit = {},
    screeningRoleAction: ScreeningRoleAction,
    onRequestScreeningRole: () -> Unit,
    smsRoleAction: SmsRoleAction,
    smsRoleRefusalFeedback: SmsRoleRefusalFeedback = SmsRoleRefusalFeedback(),
    onDismissSmsRoleRefusal: () -> Unit = {},
    onRequestSmsRole: () -> Unit,
    onSetScreeningEnabled: (Boolean) -> Unit,
    onSetScreeningRejectUnknown: (Boolean) -> Unit,
    onSetScreeningRejectWithheld: (Boolean) -> Unit,
    onSetScreeningRules: (deny: Set<String>, allow: Set<String>) -> Unit,
    onSetScreeningCountries: (CountryChoice) -> Unit,
    onSetScreeningAction: (line: String, rule: CallRule, action: CallAction?) -> Unit,
    onSetScreeningLookup: (Boolean) -> Unit,
    onSetSmsScreeningEnabled: (Boolean) -> Unit,
    onSetSmsScreeningRejectUnknown: (Boolean) -> Unit,
    onSetSmsScreeningRejectWithheld: (Boolean) -> Unit,
    onSetSmsSavedSendersOnly: (Boolean) -> Unit,
    onRenameSim: (CallLineId.Sim, String) -> Unit,
    onAllowSimAccess: () -> Unit = {},
    /** Returns false when the line could not be saved. */
    onSaveSipAccount: (SipAccount) -> Boolean,
    onDeleteSipAccount: (String) -> Unit,
    onToggleSipAccount: (SipAccount, Boolean) -> Unit,
    onReconnectAllSip: () -> Unit,
    onSetForceEmergencyViaSim: (Boolean) -> Unit,
    onSetEmergencyNoSimLine: (CallLineId?) -> Unit = {},
    onSetEmergencyLineFailLine: (CallLineId?) -> Unit = {},
    onSetEmergencyAllowUnencrypted: (Boolean) -> Unit = {},
    onSetEmergencyAllowPathSkip: (Boolean) -> Unit = {},
    onSetListTapBehavior: (ListTapBehavior) -> Unit,
    onSetDialpadCallButtonMode: (DialpadCallButtonMode) -> Unit,
    onSetDialpadSkin: (DialpadSkin) -> Unit,
    onSetOpenDialpadOnStart: (Boolean) -> Unit,
    /**
     * Issue #1186: returns the build-filtered speech codec list from the engine
     * (LinphoneEngine.getAudioCodecs: registered payloads minus AMR when the ABI/
     * variant cannot provide the vendored plugin). The dialog renders exactly
     * these and never re-adds a codec the core did not register.
     */
    onLoadAudioCodecs: () -> List<AudioCodecInfo>,
    onSaveAudioCodecs: (List<AudioCodecPreference>) -> Unit,
    onSetThemeMode: (ThemeMode) -> Unit,
    onSetDynamicColor: (Boolean) -> Unit,
    onSetCustomRingbackEnabled: (Boolean) -> Unit,
    onPickCustomRingback: (Uri) -> Result<String>,
    onResetCustomRingback: () -> Unit,
    onSetAutoStartSip: (Boolean) -> Unit,
    onSetGlyphEnabled: (Boolean) -> Unit,
    onSetRecordingConsentEnabled: (Boolean) -> Unit, // #60 persisted opt-in producer
    onSetCaptionsEnabled: (Boolean) -> Unit = {}, // #834 live captions toggle
    onSetSlowPhoneCaptions: (SlowPhoneCaptions) -> Unit = {},
    onSetTranscriptTapEnabled: (Boolean) -> Unit = {}, // NPU-transcript spike toggle
    onSetGroupRepeatCalls: (GroupRepeatCalls) -> Unit = {},
    recordings: List<org.evensteven.phone.data.RecordingFileEntry> = emptyList(),
    onDeleteRecording: (String) -> Unit = {},
    featureReadModelFlow: StateFlow<FeatureReadModel>,
    onFeatureAction: (OptionalFeature, FeatureAction) -> Unit,
    onDismiss: () -> Unit,
    onOpenSetup: () -> Unit = {},
    foregroundStarter: ForegroundServiceStarter,
    fsiCompat: CanUseFullScreenIntent,
    eventsSink: EvenStevenEventSinkSeam,
    sipAccountSeam: SipAccountSeam,
    providerMessagesSeam: ProviderMessagesSeam,
    settingsSeam: SettingsSeam,
    ringSettingsSeam: RingSettingsSeam,
    pushUiSeam: PushUiSeam,
    callCoordinatorSeam: CallCoordinatorSeam,
    spamListsSeam: SpamListsSeam,
    backupSeam: BackupSeam,
    stoppedCallsProvider: () -> List<StoppedCall> = { emptyList() },
    settingsRepository: SettingsRepository,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Held here, not in the list item: an item that rotation pushes out of view is disposed (#957).
    var pickingCountries by rememberSaveable { mutableStateOf(false) }
    var settingPerLine by rememberSaveable { mutableStateOf(false) }

    var renamingSim by remember { mutableStateOf<SimLineDescriptor?>(null) }
    var editingSip by remember { mutableStateOf<SipAccount?>(null) }
    var isCreatingSip by remember { mutableStateOf(false) }
    var showEmergencyConfirm by rememberSaveable { mutableStateOf(false) }
    var showEmergencyAdvanced by rememberSaveable { mutableStateOf(false) }
    var showSipLogs by rememberSaveable { mutableStateOf(false) }
    var showFaq by remember { mutableStateOf(false) }
    var showPrivacyNotice by remember { mutableStateOf(false) }
    var showReportProblem by rememberSaveable { mutableStateOf(false) }
    var showEmbeddedTsConfig by remember { mutableStateOf(false) }
    var showPushConfig by remember { mutableStateOf(false) }
    var showBatteryExemptionAsk by rememberSaveable { mutableStateOf(false) }
    // #844: per-account ring settings for the line cards + ring editor.
    val ringSettings by ringSettingsSeam.settings.collectAsState()
    var ringEditing by remember { mutableStateOf<RingEditTarget?>(null) }
    val pushRuntimeState by rememberPushRuntimeState(pushUiSeam)
    val distributors = remember { pushUiSeam.discoverDistributors() }
    val featureModel by featureReadModelFlow.collectAsState()
    val sipEngineSettings by sipEngineSettingsFlow.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var isIgnoringBatteryOpt by remember {
        mutableStateOf(
            runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.isIgnoringBatteryOptimizations(context.packageName)
            }.getOrDefault(true)
        )
    }
    var canUseFsi by remember {
        mutableStateOf(runCatching { fsiCompat.canUse(context) }.getOrDefault(true))
    }
    // #1402: refreshed on resume below, like canUseFsi.
    var notificationsEnabled by remember {
        mutableStateOf(MainPermissionDecisions.areNotificationsEnabled(context))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBatteryOpt = runCatching {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                    pm.isIgnoringBatteryOptimizations(context.packageName)
                }.getOrDefault(true)
                canUseFsi = runCatching { fsiCompat.canUse(context) }.getOrDefault(true)
                notificationsEnabled = MainPermissionDecisions.areNotificationsEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var audioCodecsForDialog by remember { mutableStateOf<List<AudioCodecInfo>?>(null) }

    val audioPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onPickCustomRingback(uri)
                .onSuccess { name ->
                    val saved = context.getString(R.string.custom_ringback_saved, name)
                    Toast.makeText(context, saved, Toast.LENGTH_SHORT).show()
                    eventsSink.text(kind = "toast", text = saved)
                }
                .onFailure {
                    val failed = context.getString(R.string.custom_ringback_failed)
                    Toast.makeText(context, failed, Toast.LENGTH_SHORT).show()
                    eventsSink.text(kind = "toast", text = failed)
                }
        }
    }

    ModalBottomSheet(
        modifier = Modifier.testTag("settings_sheet"),
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        // bg-tests (#489 A): register this sheet window's host (see DialpadSheet).
        RegisterLabHost(
            activityName = "org.evensteven.phone.ui.MainActivity",
            activeTab = { null },
            openDialogs = { listOf("settings_sheet") },
        )
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp)
        ) {
            item(key = "header", contentType = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_title),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.settings_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = { showFaq = true },
                        modifier = Modifier.testTag("settings_faq_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.HelpOutline,
                            contentDescription = stringResource(R.string.faq_title)
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
            }

            item(key = "setup", contentType = "settings_block") {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.setup_title)) },
                    supportingContent = { Text(stringResource(R.string.setup_row_subtitle)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .clickable(onClick = onOpenSetup)
                        .testTag("settings_setup_row")
                )
            }

            item(key = "default_dialer", contentType = "banner") {
                DefaultDialerBanner(
                    isDefaultDialer = isDefaultDialer,
                    onRequestDefaultDialer = onRequestDefaultDialer
                )
                if (roleRefused && !isDefaultDialer && !dismissRoleRefused) {
                    Spacer(Modifier.height(8.dp))
                    RoleRefusedCard(
                        context = LocalContext.current,
                        returnedResult = roleRefusedResult,
                        onDismiss = onDismissRoleRefused
                    )
                }
            }

            item(key = "call_screening_role", contentType = "banner") {
                CallScreeningBanner(
                    action = screeningRoleAction,
                    onRequestScreeningRole = onRequestScreeningRole
                )
            }

            item(key = "sms_role", contentType = "banner") {
                SmsRoleBanner(
                    action = smsRoleAction,
                    onRequestSmsRole = onRequestSmsRole
                )
                if (smsRoleRefusalIsVisible(smsRoleRefusalFeedback, smsRoleAction)) {
                    Spacer(Modifier.height(8.dp))
                    RoleRefusedCard(
                        context = context,
                        returnedResult = smsRoleRefusalFeedback.returnedResult,
                        onDismiss = onDismissSmsRoleRefusal,
                        titleRes = R.string.sms_role_refused_title,
                    )
                }
            }

            if (sipAccounts.any { it.enabled } && !notificationsEnabled) {
                item(key = "notifications_denied_banner", contentType = "banner") {
                    NotificationsDeniedBanner(
                        onOpenNotificationSettings = { MainPermissionDecisions.openNotificationSettings(context) }
                    )
                }
            }

            if (sipAccounts.any { it.enabled } && !isIgnoringBatteryOpt) {
                item(key = "battery_opt_banner", contentType = "banner") {
                    BatteryOptimizationBanner(
                        onOpenBatterySettings = { BatteryExemption.open(context) }
                    )
                }
            }

            if (
                shouldShowFsiExplainer(
                    sdkInt = Build.VERSION.SDK_INT,
                    canUseFsi = canUseFsi,
                    dismissed = settings.fsiExplainerDismissed
                )
            ) {
                item(key = "fsi_explainer", contentType = "banner") {
                    FullScreenIntentExplainerBanner(
                        onOpenSettings = { openFullScreenIntentSettings(context) },
                        onDismiss = { settingsSeam.setFsiExplainerDismissed(true) }
                    )
                }
            }

            item(key = "tailscale_card", contentType = "banner") {
                TailscaleSettingsCard(
                    state = TailscaleCardState(
                        embeddedAvailable = !org.evensteven.phone.BuildConfig.WITHOUT_EMBEDDED_TAILSCALE,
                        embeddedEnabled = settings.embeddedTailscaleEnabled,
                        embeddedState = embeddedTailscaleStatus.state,
                        embeddedTailscaleIp = embeddedTailscaleStatus.tailscaleIp,
                        embeddedDetail = embeddedTailscaleStatus.detail,
                        embeddedLoginUrl = embeddedTailscaleStatus.loginUrl,
                        systemInstalled = tailscaleStatus.isInstalled,
                        systemConnected = tailscaleStatus.isConnected,
                        systemTailscaleIp = tailscaleStatus.tailscaleIp,
                        restoredSignInInvalid = embeddedTailscaleStatus.restoredSignInInvalid
                    ),
                    onToggleEmbedded = onToggleEmbeddedTailscale,
                    onOpenEmbeddedLogin = onOpenEmbeddedTailscaleLogin,
                    onAskNewSignInAddress = onAskNewSignInAddress,
                    onConfigureClick = { showEmbeddedTsConfig = true },
                    onRefreshSystem = onRefreshTailscale,
                    onOpenSystem = onOpenTailscale
                )
            }

            item(key = "push_card", contentType = "push_card") {
                PushSettingsCard(
                    state = PushCardState(
                        pushEnabled = settings.pushEnabled,
                        pushConnected = pushRuntimeState.connected,
                        pushStatusDetail = pushRuntimeState.statusDetail,
                        pushMode = settings.pushMode,
                        displayEndpoint = pushRuntimeState.endpointUrl.ifBlank {
                            pushUiSeam.currentDisplayEndpoint()
                        }
                    ),
                    onTogglePush = { enabled ->
                        settingsSeam.setPushEnabled(enabled)
                        if (enabled) {
                            foregroundStarter.startSipForegroundService(context)
                        }
                        pushUiSeam.startOrUpdate()
                        if (settings.pushRfc8599Enabled) {
                            callCoordinatorSeam.syncSipAccounts(sipAccounts)
                        }
                    },
                    onConfigureClick = { showPushConfig = true },
                    onCopyEndpointClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Push Endpoint", pushUiSeam.currentShareableEndpoint()))
                        Toast.makeText(context, R.string.push_endpoint_copied, Toast.LENGTH_SHORT).show()
                        eventsSink.text(
                            kind = "toast",
                            text = context.getString(R.string.push_endpoint_copied)
                        )
                    },
                    onTestWakeClick = {
                        pushUiSeam.handleIncomingPushWake()
                        Toast.makeText(context, R.string.push_test_triggered, Toast.LENGTH_SHORT).show()
                        eventsSink.text(
                            kind = "toast",
                            text = context.getString(R.string.push_test_triggered)
                        )
                    }
                )
            }

            item(key = "push_wake_choice", contentType = "push_wake_choice") {
                PushWakeChoiceSection(
                    state = PushWakeChoiceState(
                        selected = settings.pushWakeChoice,
                        distributorLabel = distributors.firstOrNull { it.packageName == settings.pushDistributorPackage }?.label
                            ?: distributors.firstOrNull()?.label.orEmpty(),
                        unifiedPushEndpoint = settings.pushUnifiedEndpoint,
                        ntfyServerUrl = settings.pushNtfyServerUrl,
                        ntfyTopic = settings.pushNtfyTopic,
                        runtimeConnected = pushRuntimeState.connected,
                        runtimeDetail = pushRuntimeState.statusDetail,
                        // zero-GMS build, Firebase/GMS excluded in app/build.gradle.kts and the
                        // manifest merger removal; no Google push code exists in this tree
                        googleAvailable = false,
                        sipRegisteredAccounts = statuses.values.count { it.state == RegistrationState.REGISTERED },
                        lastWakeAtMs = pushRuntimeState.lastWakeAtMs
                    ),
                    onSelect = { choice ->
                        settingsSeam.setPushWakeChoice(choice.name)
                        if (choice != PushWakeChoice.ALWAYS_ON) foregroundStarter.startSipForegroundService(context)
                        pushUiSeam.startOrUpdate()
                        if (settings.pushRfc8599Enabled) callCoordinatorSeam.syncSipAccounts(sipAccounts)
                    },
                    onConfigure = { showPushConfig = true },
                    onTest = { pushUiSeam.handleIncomingPushWake() }
                )
            }

            item(key = "sim_header", contentType = "section_header") {
                SimSectionHeader(
                    status = simInventory.status,
                    hasLines = simInventory.lines.isNotEmpty(),
                    discoveryError = simInventory.discoveryError,
                    androidRefusedRead = simInventory.androidRefusedRead,
                    isDefaultDialer = isDefaultDialer,
                    onAllowAccess = onAllowSimAccess,
                    onSetDefaultDialer = onRequestDefaultDialer
                )
            }

            items(simInventory.lines, key = { "sim_${it.id.storageKey}" }, contentType = { "sim_card" }) { sim ->
                val binding = simInventory.bindings.firstOrNull { it.descriptor.id == sim.id }
                val ringKey = RingAccountKeys.sim(
                    subscriptionId = binding?.subscriptionId,
                    slotIndex = sim.slotIndex,
                    handleId = sim.id.handleId
                )
                SimLineCard(
                    sim = sim,
                    ringSummary = ringSummaryText(ringSettings[ringKey]),
                    onRenameClick = { renamingSim = it },
                    onRingClick = { ringEditing = RingEditTarget(ringKey, it.effectiveLabel) }
                )
            }

            item(key = "sip_header", contentType = "section_header") {
                SipSectionHeader(
                    isEmpty = sipAccounts.isEmpty(),
                    onReconnectAll = onReconnectAllSip,
                    onAddClick = {
                        editingSip = null
                        isCreatingSip = true
                    }
                )
            }

            item(key = "sip_store_notice", contentType = "store_notice") { LineStoreNotice(sipAccountSeam, callCoordinatorSeam, foregroundStarter) }

            items(sipAccounts, key = { "sip_${it.id}" }, contentType = { "sip_card" }) { acc ->
                val ringKey = RingAccountKeys.sip(acc.id)
                SipAccountCard(
                    acc = acc,
                    status = statuses[acc.id],
                    ringSummary = ringSummaryText(ringSettings[ringKey]),
                    onToggle = onToggleSipAccount,
                    onEditClick = {
                        editingSip = it
                        isCreatingSip = true
                    },
                    onDeleteClick = onDeleteSipAccount,
                    onRingClick = { ringEditing = RingEditTarget(ringKey, it.effectiveLabel) },
                    // Issue #752: same enable path as the Network card switch.
                    onTurnOnBuiltInTailscale = { onToggleEmbeddedTailscale(true) },
                    builtInTailscaleEnabled = settings.embeddedTailscaleEnabled
                )
                MessageServerRow(acc, eventsSink, sipAccountSeam, providerMessagesSeam)
                VoipMsTokenRow(acc, sipAccountSeam, providerMessagesSeam)
                VoipMsDidRow(acc, sipAccountSeam, providerMessagesSeam)
                MailboxRow(acc, eventsSink, sipAccountSeam, providerMessagesSeam, settingsSeam)
            }

            item(key = "sip_engine", contentType = "settings_block") {
                SipEngineSection(
                    state = sipEngineSettings,
                    onSelect = onRequestSipEngine
                )
            }

            item(key = "strict_routing", contentType = "settings_block") {
                RoutingSettingsSection(
                    state = RoutingSectionState(
                        forceEmergencyViaSim = settings.forceEmergencyViaSim,
                        listTapBehavior = settings.listTapBehavior,
                        dialpadCallButtonMode = settings.dialpadCallButtonMode,
                        openDialpadOnStart = settings.openDialpadOnStart,
                        emergencyAllowUnencrypted = settings.emergencyAllowUnencrypted,
                        emergencyAllowPathSkip = settings.emergencyAllowPathSkip
                    ),
                    onForceEmergencyToggled = { enable ->
                        if (enable) onSetForceEmergencyViaSim(true) else showEmergencyConfirm = true
                    },
                    onSetListTapBehavior = onSetListTapBehavior,
                    onSetDialpadCallButtonMode = onSetDialpadCallButtonMode,
                    onSetOpenDialpadOnStart = onSetOpenDialpadOnStart,
                    onEmergencyAdvancedClick = { showEmergencyAdvanced = true }
                )
            }

            item(key = "call_screening", contentType = "settings_block") {
                ScreeningSettingsSection(
                    state = ScreeningSectionState(
                        enabled = settings.screeningEnabled,
                        rejectUnknown = settings.screeningActions.rejectsOnAllLines(CallRule.NOT_CONTACT),
                        rejectWithheld = settings.screeningActions.rejectsOnAllLines(CallRule.HIDDEN),
                        explicitDeny = settings.screeningExplicitDeny,
                        explicitAllow = settings.screeningExplicitAllow,
                        allowedCountries = settings.screeningAllowedCountries,
                        rejectScamCodes = settings.screeningActions.rejectsOnAllLines(CallRule.SCAM_CODE),
                        scamCodeExceptions = settings.screeningScamCodeExceptions,
                        lookupOn = settings.screeningActions.lookupOnAllLines(),
                        severalLines = severalLookupLines(
                            simInventory.lines.map { sim ->
                                val binding = simInventory.bindings.firstOrNull { it.descriptor.id == sim.id }
                                RingAccountKeys.sim(binding?.subscriptionId, sim.slotIndex, sim.id.handleId)
                            } + sipAccounts.map { RingAccountKeys.sip(it.id) }
                        )
                    ),
                    onSetScreeningEnabled = onSetScreeningEnabled,
                    onSetScreeningRejectUnknown = onSetScreeningRejectUnknown,
                    onSetScreeningRejectWithheld = onSetScreeningRejectWithheld,
                    onSetScreeningRules = onSetScreeningRules,
                    onPickCountries = { pickingCountries = true },
                    onSetPerLine = { settingPerLine = true },
                    onSetScreeningLookup = onSetScreeningLookup,
                    roleMissing = screeningRoleAction == ScreeningRoleAction.REQUEST_SCREENING ||
                        screeningRoleAction == ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS,
                    onRequestScreeningRole = onRequestScreeningRole,
                    regionIso = homeCountry(context),
                )
                SpamListsSettings(canAdd = settings.screeningEnabled, spamLists = spamListsSeam)
            }

            item(key = "phoneblock", contentType = "settings_block") {
                PhoneBlockSettingsSection(
                    onCheck = { token ->
                        when (val result = PhoneBlockClient().verifyKey(token)) {
                            is PhoneBlockClient.Result.Ok -> PhoneBlockCheckResult.OK
                            PhoneBlockClient.Result.Invalid -> PhoneBlockCheckResult.INVALID
                            is PhoneBlockClient.Result.Network -> PhoneBlockCheckResult.INVALID
                            is PhoneBlockClient.Result.Error -> PhoneBlockCheckResult.INVALID
                        }
                    },
                    onClear = { PhoneBlockKeyStore(context).clear() }
                )
            }

            item(key = "sms_screening", contentType = "settings_block") {
                SmsScreeningSettingsSection(
                    state = SmsScreeningSectionState(
                        enabled = settings.smsScreeningEnabled,
                        rejectUnknown = settings.smsScreeningRejectUnknown,
                        rejectWithheld = settings.smsScreeningRejectWithheld,
                        savedSendersOnly = settings.smsSavedSendersOnly
                    ),
                    onSetSmsScreeningEnabled = onSetSmsScreeningEnabled,
                    onSetSmsScreeningRejectUnknown = onSetSmsScreeningRejectUnknown,
                    onSetSmsScreeningRejectWithheld = onSetSmsScreeningRejectWithheld,
                    onSetSmsSavedSendersOnly = onSetSmsSavedSendersOnly
                )
            }

            optionalMailboxSettings(context)

            item(key = "contacts_recents", contentType = "settings_block") {
                SettingsContactsRecentsSection(
                    style = settings.contactListStyle,
                    onStyleChange = { settingsRepository.setContactListStyle(it) },
                    groupRepeatCalls = settings.groupRepeatCalls,
                    onSetGroupRepeatCalls = onSetGroupRepeatCalls,
                    onManageContacts = {
                        for (spec in manageContactsSpecs()) {
                            val intent = Intent(spec.action).apply {
                                spec.categories.forEach { addCategory(it) }
                                val uri = spec.dataUri?.let { Uri.parse(it) }
                                when {
                                    uri != null && spec.type != null -> setDataAndType(uri, spec.type)
                                    uri != null -> data = uri
                                    spec.type != null -> setType(spec.type)
                                }
                            }
                            if (intent.resolveActivity(context.packageManager) != null &&
                                runCatching { context.startActivity(intent) }.isSuccess
                            ) {
                                break
                            }
                        }
                    }
                )
            }

            item(key = "appearance_audio", contentType = "settings_block") {
                AppearanceSettingsSection(
                    state = AppearanceSectionState(
                        themeMode = settings.themeMode,
                        dialpadSkin = settings.dialpadSkin,
                        dynamicColor = settings.dynamicColor,
                        showDynamicColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                        customRingbackEnabled = settings.customRingbackEnabled,
                        customRingbackHasPath = !settings.customRingbackPath.isNullOrBlank(),
                        customRingbackName = settings.customRingbackName,
                        autoStartSipOnBoot = settings.autoStartSipOnBoot,
                        nothingGlyphEnabled = settings.nothingGlyphEnabled,
                        recordingConsentEnabled = settings.recordingConsentEnabled,
                        transcriptTapEnabled = settings.transcriptTapEnabled
                    ),
                    onSetThemeMode = onSetThemeMode,
                    onSetDialpadSkin = onSetDialpadSkin,
                    onSetDynamicColor = onSetDynamicColor,
                    onCustomRingbackToggled = { enabled ->
                        if (enabled && settings.customRingbackPath.isNullOrBlank()) {
                            audioPickerLauncher.launch(arrayOf("audio/*"))
                        } else {
                            onSetCustomRingbackEnabled(enabled)
                        }
                    },
                    onPickRingbackClick = { audioPickerLauncher.launch(arrayOf("audio/*")) },
                    onResetRingback = onResetCustomRingback,
                    // Issue #1186: the list is already build-filtered by the engine; render
                    // it as-is and never re-add AMR/G.722/GSM/iLBC here.
                    onOpenAudioCodecs = { audioCodecsForDialog = onLoadAudioCodecs() },
                    onSetAutoStartSip = onSetAutoStartSip,
                    onSetGlyphEnabled = onSetGlyphEnabled,
                    onSetRecordingConsentEnabled = onSetRecordingConsentEnabled,
                    captionsEnabled = settings.captionsEnabled,
                    simLabels = simInventory.lines.map { it.effectiveLabel },
                    onSetCaptionsEnabled = onSetCaptionsEnabled,
                    slowPhoneCaptions = settings.slowPhoneCaptions,
                    onSetSlowPhoneCaptions = onSetSlowPhoneCaptions,
                    onSetTranscriptTapEnabled = onSetTranscriptTapEnabled,
                    recordings = recordings,
                    onDeleteRecording = onDeleteRecording,
                    onShowFaq = { showFaq = true },
                    onShowPrivacyNotice = { showPrivacyNotice = true },
                    onShowReportProblem = { showReportProblem = true },
                    showSipLogs = showSipLogs,
                    onToggleSipLogs = { showSipLogs = !showSipLogs },
                    // #834: installed NPU pack block (size, licence
                    // links, guarded remove); self-hides when absent.
                    npuBlock = { NpuCaptionSettingsSection() }
                )
            }

            // Issue #22: passphrase-protected backup and restore of settings.
            item(key = "backup_restore", contentType = "settings_block") {
                SettingsBackupSection(backupSeam)
            }

            item(key = "features", contentType = "settings_block") {
                FeatureSettingsSection(model = featureModel, onAction = onFeatureAction)
            }

            // Lab remote-control settings block (renders nothing in
            // switch-off builds). Pairing is via adb-provisioned keys on
            // debuggable builds only; see docs/REMOTE-CONTROL.md.
            item(key = "lab_control", contentType = "settings_block") {
                LabSettingsBlock()
            }

            if (showSipLogs) {
                item(key = "sip_log_panel", contentType = "sip_logs") {
                    SipLogPanel(
                        sipLogsFlow = sipLogsFlow,
                        sipLoggingEnabledFlow = sipLoggingEnabledFlow,
                        onSetSipLoggingEnabled = onSetSipLoggingEnabled,
                        onClearSipLogs = onClearSipLogs,
                        eventsSink = eventsSink
                    )
                }
            }
        }
    }

    // After the sheet, so that a restored picker's window opens above it.
    if (pickingCountries) {
        val context = LocalContext.current
        CountryPickerDialog(
            initial = CountryChoice.fromStored(
                settings.screeningAllowedCountries,
                settings.screeningActions.rejectsOnAllLines(CallRule.SCAM_CODE),
                settings.screeningScamCodeExceptions
            ),
            homeCountry = remember(context) { homeCountry(context) },
            onSave = {
                onSetScreeningCountries(it)
                pickingCountries = false
            },
            onDismiss = { pickingCountries = false }
        )
    }

    if (settingPerLine) {
        val toneTitle = stringResource(R.string.screening_tone_title)
        val spamLists by spamListsSeam.lists.collectAsState()
        ScreeningPerLineDialog(
            lines = simInventory.lines.map { sim ->
                val binding = simInventory.bindings.firstOrNull { it.descriptor.id == sim.id }
                ScreeningLine(
                    RingAccountKeys.sim(binding?.subscriptionId, sim.slotIndex, sim.id.handleId),
                    sim.effectiveLabel
                )
            } + sipAccounts.map { ScreeningLine(RingAccountKeys.sip(it.id), it.effectiveLabel) },
            // The lists keep their own choices; reading them here follows every change.
            actions = spamLists.fold(settings.screeningActions) { all, list ->
                all.withRule(CallRule.spamList(list.id), list.actions.mapValues { (_, key) -> CallAction.of(key)!! })
            },
            spamLists = spamLists.map { ScreeningList(CallRule.spamList(it.id), it.name) },
            allowedCountries = settings.screeningAllowedCountries,
            isDefaultDialer = isDefaultDialer,
            toneSummary = ringSummaryText(ringSettings[RingAccountKeys.SCREENING]),
            onChoose = onSetScreeningAction,
            onPickTone = { ringEditing = RingEditTarget(RingAccountKeys.SCREENING, toneTitle) },
            onDismiss = { settingPerLine = false }
        )
    }

    renamingSim?.let { sim ->
        SimRenameDialog(
            sim = sim,
            onRenameSim = onRenameSim,
            onDismiss = { renamingSim = null }
        )
    }

    if (showEmergencyConfirm) {
        EmergencyDisableDialog(
            onConfirm = {
                onSetForceEmergencyViaSim(false)
                showEmergencyConfirm = false
            },
            onDismiss = { showEmergencyConfirm = false }
        )
    }

    if (showEmergencyAdvanced) {
        EmergencyRoutingAdvancedDialog(
            sims = simInventory.lines,
            sipAccounts = sipAccounts,
            noSimLine = settings.emergencyNoSimLine,
            lineFailLine = settings.emergencyLineFailLine,
            allowUnencrypted = settings.emergencyAllowUnencrypted,
            allowPathSkip = settings.emergencyAllowPathSkip,
            onSetNoSimLine = onSetEmergencyNoSimLine,
            onSetLineFailLine = onSetEmergencyLineFailLine,
            onSetAllowUnencrypted = onSetEmergencyAllowUnencrypted,
            onSetAllowPathSkip = onSetEmergencyAllowPathSkip,
            onDismiss = { showEmergencyAdvanced = false }
        )
    }

    if (isCreatingSip) {
        SipAccountEditorDialog(
            existing = editingSip,
            embeddedTailscaleEnabled = settings.embeddedTailscaleEnabled,
            onSave = { account ->
                val saved = onSaveSipAccount(account)
                // The banner remains regardless.
                if (
                    BatteryExemptionPolicy.shouldAsk(
                        saved = saved,
                        enabled = account.enabled,
                        wasEnabled = editingSip?.enabled == true,
                        exempt = isIgnoringBatteryOpt,
                        asked = settings.batteryExemptionAsked,
                    )
                ) {
                    showBatteryExemptionAsk = true
                }
                isCreatingSip = false
                editingSip = null
            },
            onDismiss = {
                isCreatingSip = false
                editingSip = null
            }
        )
    }

    if (showBatteryExemptionAsk) {
        AlertDialog(
            onDismissRequest = {
                settingsSeam.setBatteryExemptionAsked()
                showBatteryExemptionAsk = false
            },
            title = { Text(stringResource(R.string.battery_exemption_ask_title)) },
            text = { Text(stringResource(R.string.battery_exemption_ask_body)) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("battery_exemption_allow_button"),
                    onClick = {
                        settingsSeam.setBatteryExemptionAsked()
                        showBatteryExemptionAsk = false
                        BatteryExemption.open(context)
                    },
                ) {
                    Text(stringResource(R.string.allow))
                }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.testTag("battery_exemption_not_now_button"),
                    onClick = {
                        settingsSeam.setBatteryExemptionAsked()
                        showBatteryExemptionAsk = false
                    },
                ) {
                    Text(stringResource(R.string.exit_prompt_not_now))
                }
            },
        )
    }

    if (showEmbeddedTsConfig) {
        EmbeddedTailscaleConfigDialog(
            initialHostname = settings.embeddedTailscaleHostname,
            initialAuthKey = currentTailscaleAuthKey,
            initialControlUrl = settings.embeddedTailscaleControlUrl,
            isRunning = embeddedTailscaleStatus.state == EmbeddedTailscaleState.RUNNING,
            onSave = { hostname, authKey, controlUrl ->
                onConfigureEmbeddedTailscale(hostname, authKey, controlUrl)
            },
            onLogout = { onLogoutEmbeddedTailscale() },
            onDismiss = { showEmbeddedTsConfig = false }
        )
    }

    if (showPushConfig) {
        PushConfigDialog(
            initialMode = settings.pushMode,
            initialDistributorPackage = settings.pushDistributorPackage,
            initialUnifiedEndpoint = settings.pushUnifiedEndpoint,
            initialNtfyServerUrl = settings.pushNtfyServerUrl,
            initialNtfyTopic = settings.pushNtfyTopic,
            initialNtfyToken = pushUiSeam.getNtfyAuthToken(),
            initialRfc8599Enabled = settings.pushRfc8599Enabled,
            initialWebPushEncrypted = settings.pushWebPushEncrypted,
            distributorDiscovery = { pushUiSeam.discoverDistributors().map { PushDistributorInfo(it.packageName, it.label) } },
            shareableEndpointProvider = { mode, previewEndpoint, webPush ->
                if (mode == PushMode.UNIFIED_PUSH && webPush) {
                    val keys = pushUiSeam.getOrCreateKeys()
                    WebPushCrypto.subscriptionJson(
                        previewEndpoint,
                        WebPushCrypto.Keys(keys.privateKeyPkcs8, keys.publicKey, keys.authSecret),
                    )
                } else {
                    previewEndpoint
                }
            },
            onSave = { save ->
                val prevDist = settings.pushDistributorPackage
                if (save.mode == PushMode.UNIFIED_PUSH && prevDist.isNotBlank() && prevDist != save.selectedDistributor) {
                    // Fault F1 fix: begin the switch; the old distributor is
                    // retired only after register(new) -> endpoint -> test push.
                    pushUiSeam.beginDistributorSwitch(prevDist)
                }
                settingsSeam.setPushMode(save.mode.name)
                if (save.mode == PushMode.UNIFIED_PUSH) {
                    settingsSeam.setPushDistributorPackage(save.selectedDistributor)
                } else {
                    settingsSeam.setPushNtfyConfig(save.ntfyServer, save.ntfyTopic)
                    pushUiSeam.setNtfyAuthToken(save.ntfyToken)
                }
                settingsSeam.setPushRfc8599Enabled(save.rfc8599Enabled)
                settingsSeam.setPushWebPushEncrypted(save.webPushEncrypted)
                if (settings.pushEnabled) {
                    foregroundStarter.startSipForegroundService(context)
                    pushUiSeam.startOrUpdate()
                }
                callCoordinatorSeam.syncSipAccounts(sipAccounts)
            },
            onDismiss = { showPushConfig = false },
            eventsSink = eventsSink
        )
    }

    audioCodecsForDialog?.let { initialCodecs ->
        AudioCodecsDialog(
            initialCodecs = initialCodecs,
            onSave = { updated ->
                onSaveAudioCodecs(audioCodecPreferencesForSave(updated))
                audioCodecsForDialog = null
            },
            onDismiss = { audioCodecsForDialog = null }
        )
    }

    if (showFaq) {
        FaqDialog(onDismiss = { showFaq = false })
    }

    if (showPrivacyNotice) {
        PrivacyNoticeDialog(onDismiss = { showPrivacyNotice = false }, eventsSink = eventsSink)
    }

    // #844: per-line ring editor (SIM line or SIP account), persisted through
    // the ring repository and applied live by IncomingRingController.
    ringEditing?.let { target ->
        RingSettingsDialog(
            accountLabel = target.label,
            toneOnly = target.accountKey == RingAccountKeys.SCREENING,
            initial = ringSettings[target.accountKey] ?: AccountRingSettings.DEFAULT,
            onPickCustomTone = { uri ->
                ringSettingsSeam.importCustomTone(target.accountKey, uri)
            },
            onSave = { updated ->
                // #844: leaving a custom tone deletes its copied file too, so
                // app storage never keeps a tone nothing references any more.
                val previous = ringSettings[target.accountKey] ?: AccountRingSettings.DEFAULT
                if (previous.tone is RingTone.Custom && updated.tone !is RingTone.Custom) {
                    ringSettingsSeam.clearCustomTone(target.accountKey)
                }
                ringSettingsSeam.set(target.accountKey, updated)
            },
            onDismiss = { ringEditing = null }
        )
    }

    if (showReportProblem) {
        ReportProblemDialog(stoppedCallsProvider = stoppedCallsProvider, onDismiss = { showReportProblem = false })
    }
}

/**
 * Live runtime push state for the settings UI, driven through the
 * [PushUiSeam] contract: the listener receives the current state
 * immediately, then every change, mirroring collectAsState on the manager's
 * state flow without the UI reaching the manager itself.
 */
@Composable
private fun rememberPushRuntimeState(delegate: PushUiSeam): State<SeamPushRuntimeState> {
    val state = remember { mutableStateOf(delegate.currentState()) }
    DisposableEffect(delegate) {
        val unsubscribe = delegate.observeState { state.value = it }
        onDispose { unsubscribe() }
    }
    return state
}

/**
 * Opens the per-app full-screen-intent settings page (API 34+). Guarded by
 * [android.content.pm.PackageManager.resolveActivity]; falls back to the
 * app-details page when the intent cannot be resolved or launched. Only
 * called from the settings explainer, which is visible on API 34+ only.
 */
@SuppressLint("NewApi")
private fun openFullScreenIntentSettings(context: Context) {
    val fsiIntent = Intent(
        Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
        Uri.fromParts("package", context.packageName, null)
    )
    if (fsiIntent.resolveActivity(context.packageManager) != null &&
        runCatching { context.startActivity(fsiIntent) }.isSuccess
    ) {
        return
    }
    org.evensteven.phone.ui.MicGrantLeaveWatch.arm()
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )
        )
    }
}

/** #844: which line the ring editor is open for. */
private data class RingEditTarget(val accountKey: String, val label: String)
