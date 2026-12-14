package org.evensteven.phone.ui.settings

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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.ArrowDropUp
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.data.AppSettings
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.SimStatus
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.network.EmbeddedTailscaleState
import org.evensteven.phone.network.EmbeddedTailscaleStatus
import org.evensteven.phone.network.TailscaleMonitor
import org.evensteven.phone.network.TailscaleStatus
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.UnifiedPushProtocol
import org.evensteven.phone.push.WebPushCrypto
import org.evensteven.phone.service.SipForegroundService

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
    tailscaleStatus: TailscaleStatus,
    embeddedTailscaleStatus: EmbeddedTailscaleStatus,
    currentTailscaleAuthKey: String,
    onRefreshTailscale: () -> Unit,
    onOpenTailscale: () -> Unit,
    onToggleEmbeddedTailscale: (Boolean) -> Unit,
    onOpenEmbeddedTailscaleLogin: () -> Unit,
    onConfigureEmbeddedTailscale: (hostname: String, authKey: String, controlUrl: String) -> Unit,
    onLogoutEmbeddedTailscale: () -> Unit,
    settings: AppSettings,
    isDefaultDialer: Boolean,
    onRequestDefaultDialer: () -> Unit,
    onRenameSim: (CallLineId.Sim, String) -> Unit,
    onSaveSipAccount: (SipAccount) -> Unit,
    onDeleteSipAccount: (String) -> Unit,
    onToggleSipAccount: (SipAccount, Boolean) -> Unit,
    onReconnectAllSip: () -> Unit,
    onSetForceEmergencyViaSim: (Boolean) -> Unit,
    onSetListTapBehavior: (ListTapBehavior) -> Unit,
    onSetDialpadCallButtonMode: (DialpadCallButtonMode) -> Unit,
    onSetDialpadSkin: (DialpadSkin) -> Unit,
    onSetOpenDialpadOnStart: (Boolean) -> Unit,
    onLoadAudioCodecs: () -> List<AudioCodecInfo>,
    onSaveAudioCodecs: (List<AudioCodecPreference>) -> Unit,
    onSetThemeMode: (ThemeMode) -> Unit,
    onSetDynamicColor: (Boolean) -> Unit,
    onSetCustomRingbackEnabled: (Boolean) -> Unit,
    onPickCustomRingback: (Uri) -> Result<String>,
    onResetCustomRingback: () -> Unit,
    onSetAutoStartSip: (Boolean) -> Unit,
    onSetGlyphEnabled: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var renamingSim by remember { mutableStateOf<SimLineDescriptor?>(null) }
    var editingSip by remember { mutableStateOf<SipAccount?>(null) }
    var isCreatingSip by remember { mutableStateOf(false) }
    var showEmergencyConfirm by remember { mutableStateOf(false) }
    var showSipLogs by remember { mutableStateOf(false) }
    var showFaq by remember { mutableStateOf(false) }
    var showEmbeddedTsConfig by remember { mutableStateOf(false) }
    var showPushConfig by remember { mutableStateOf(false) }
    val app = remember { EvenStevenApp.instance }
    val pushRuntimeState by app.pushNotificationManager.state.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var isIgnoringBatteryOpt by remember {
        mutableStateOf(
            runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.isIgnoringBatteryOptimizations(context.packageName)
            }.getOrDefault(true)
        )
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBatteryOpt = runCatching {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                    pm.isIgnoringBatteryOptimizations(context.packageName)
                }.getOrDefault(true)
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
                    Toast.makeText(
                        context,
                        context.getString(R.string.custom_ringback_saved, name),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .onFailure {
                    Toast.makeText(
                        context,
                        context.getString(R.string.custom_ringback_failed),
                        Toast.LENGTH_SHORT
                    ).show()
                }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        // LazyColumn eliminates nested-scroll jank and lazily composes SIM/SIP cards & logs
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp)
        ) {
            // Header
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
                    IconButton(onClick = { showFaq = true }) {
                        Icon(
                            Icons.AutoMirrored.Rounded.HelpOutline,
                            contentDescription = stringResource(R.string.faq_title)
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
            }

            // Default Phone App status card
            item(key = "default_dialer", contentType = "banner") {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = if (isDefaultDialer) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isDefaultDialer) Icons.Rounded.CheckCircle else Icons.Rounded.PhoneAndroid,
                            contentDescription = null,
                            tint = if (isDefaultDialer) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            }
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = if (isDefaultDialer) {
                                    stringResource(R.string.default_dialer_active)
                                } else {
                                    stringResource(R.string.default_dialer_title)
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium
                            )
                            if (!isDefaultDialer) {
                                Text(
                                    text = stringResource(R.string.default_dialer_subtitle),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                        if (!isDefaultDialer) {
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = onRequestDefaultDialer) {
                                Text(stringResource(R.string.set_default))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }

            // Battery Optimization (Doze) warning banner for reliable background SIP calls
            if (sipAccounts.any { it.enabled } && !isIgnoringBatteryOpt) {
                item(key = "battery_opt_banner", contentType = "banner") {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BatteryAlert,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.battery_opt_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                                Text(
                                    text = stringResource(R.string.battery_opt_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            FilledTonalButton(
                                onClick = {
                                    val opened = runCatching {
                                        context.startActivity(
                                            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                        )
                                    }.isSuccess
                                    if (!opened) {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    Uri.fromParts("package", context.packageName, null)
                                                )
                                            )
                                        }
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(stringResource(R.string.battery_opt_action))
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                }
            }

            // Built-in Userspace Tailscale (tsnet) + System Tailscale Card
            item(key = "tailscale_card", contentType = "banner") {
                val embState = embeddedTailscaleStatus.state
                val tsDotColor = when {
                    embState == EmbeddedTailscaleState.RUNNING -> Color(0xFF34A853)
                    embState == EmbeddedTailscaleState.STARTING -> Color(0xFFFBBC04)
                    embState == EmbeddedTailscaleState.NEEDS_LOGIN -> Color(0xFFFF9800)
                    embState == EmbeddedTailscaleState.ERROR -> MaterialTheme.colorScheme.error
                    tailscaleStatus.isConnected -> Color(0xFF34A853)
                    else -> MaterialTheme.colorScheme.outline
                }
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Rounded.VpnLock,
                                contentDescription = null,
                                tint = if (embState == EmbeddedTailscaleState.RUNNING || tailscaleStatus.isConnected) {
                                    Color(0xFF34A853)
                                } else {
                                    MaterialTheme.colorScheme.primary
                                }
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = stringResource(R.string.ts_embedded_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(tsDotColor)
                                    )
                                }
                                val statusText = when (embState) {
                                    EmbeddedTailscaleState.RUNNING ->
                                        stringResource(
                                            R.string.ts_embedded_connected,
                                            embeddedTailscaleStatus.tailscaleIp.ifBlank { "100.x" }
                                        )
                                    EmbeddedTailscaleState.STARTING ->
                                        stringResource(R.string.ts_embedded_starting)
                                    EmbeddedTailscaleState.NEEDS_LOGIN ->
                                        stringResource(R.string.ts_embedded_needs_login)
                                    EmbeddedTailscaleState.ERROR ->
                                        stringResource(
                                            R.string.ts_embedded_error,
                                            embeddedTailscaleStatus.detail.ifBlank { "error" }
                                        )
                                    EmbeddedTailscaleState.STOPPED -> when {
                                        tailscaleStatus.isConnected && tailscaleStatus.tailscaleIp != null ->
                                            stringResource(R.string.tailscale_connected, tailscaleStatus.tailscaleIp)
                                        else ->
                                            stringResource(R.string.ts_embedded_subtitle)
                                    }
                                }
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (embState == EmbeddedTailscaleState.ERROR) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = settings.embeddedTailscaleEnabled,
                                onCheckedChange = onToggleEmbeddedTailscale
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (embState == EmbeddedTailscaleState.NEEDS_LOGIN && embeddedTailscaleStatus.loginUrl.isNotBlank()) {
                                Button(
                                    onClick = onOpenEmbeddedTailscaleLogin,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                ) {
                                    Text(stringResource(R.string.ts_embedded_sign_in))
                                }
                            }
                            OutlinedButton(
                                onClick = { showEmbeddedTsConfig = true },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(stringResource(R.string.ts_embedded_configure))
                            }
                            Spacer(Modifier.weight(1f))
                            if (tailscaleStatus.isInstalled && !settings.embeddedTailscaleEnabled) {
                                IconButton(onClick = onRefreshTailscale, modifier = Modifier.size(32.dp)) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                TextButton(onClick = onOpenTailscale) {
                                    Text(stringResource(R.string.tailscale_open))
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }

            // ================= PUSH NOTIFICATIONS (UNIFIEDPUSH / NTFY) =================
            item(key = "push_card", contentType = "push_card") {
                val pushActive = settings.pushEnabled
                val pushColor = when {
                    pushActive && pushRuntimeState.connected -> Color(0xFF34A853)
                    pushActive -> Color(0xFFFBBC04)
                    else -> MaterialTheme.colorScheme.outline
                }
                val displayEndpoint = pushRuntimeState.endpointUrl.ifBlank {
                    app.pushNotificationManager.currentDisplayEndpoint()
                }
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.NotificationsActive,
                                contentDescription = null,
                                tint = if (pushActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(pushColor)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.push_card_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                val subtitleText = when {
                                    !pushActive -> stringResource(R.string.push_status_disabled)
                                    pushRuntimeState.statusDetail.isNotBlank() ->
                                        "${if (settings.pushMode == PushMode.DIRECT_NTFY) "ntfy" else "UnifiedPush"} • ${pushRuntimeState.statusDetail}"
                                    else -> stringResource(R.string.push_status_active)
                                }
                                Text(
                                    text = subtitleText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = settings.pushEnabled,
                                onCheckedChange = { enabled ->
                                    app.settingsRepository.setPushEnabled(enabled)
                                    if (enabled) {
                                        SipForegroundService.start(context)
                                    }
                                    app.pushNotificationManager.startOrUpdate()
                                    if (settings.pushRfc8599Enabled) {
                                        app.callCoordinator.syncSipAccounts(sipAccounts)
                                    }
                                }
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { showPushConfig = true },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(stringResource(R.string.ts_embedded_configure))
                            }
                            if (displayEndpoint.isNotBlank()) {
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("Push Endpoint", app.pushNotificationManager.currentShareableEndpoint()))
                                        Toast.makeText(context, R.string.push_endpoint_copied, Toast.LENGTH_SHORT).show()
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.push_copy_endpoint))
                                }
                            }
                            Spacer(Modifier.weight(1f))
                            if (pushActive) {
                                TextButton(
                                    onClick = {
                                        app.pushNotificationManager.handleIncomingPushWake("Test", "manual")
                                        Toast.makeText(context, R.string.push_test_triggered, Toast.LENGTH_SHORT).show()
                                    }
                                ) {
                                    Text(stringResource(R.string.push_test_wake))
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }

            // ================= SIM CARDS =================
            item(key = "sim_header", contentType = "section_header") {
                SectionHeader(title = stringResource(R.string.section_sim_cards))
                Spacer(Modifier.height(8.dp))
                if (simInventory.lines.isEmpty()) {
                    val message = when (simInventory.status) {
                        SimStatus.RESTRICTED -> R.string.sim_permission_required
                        SimStatus.UNAVAILABLE -> R.string.sim_discovery_unavailable
                        else -> R.string.sim_none_detected
                    }
                    Text(
                        text = stringResource(message),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 6.dp)
                    )
                }
            }

            items(simInventory.lines, key = { "sim_${it.id.storageKey}" }, contentType = { "sim_card" }) { sim ->
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.SimCard,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = sim.effectiveLabel,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val sub = buildList {
                                if (sim.systemLabel.isNotBlank() && sim.systemLabel != sim.effectiveLabel) {
                                    add(sim.systemLabel)
                                }
                                if (sim.phoneNumber.isNotBlank()) add(sim.phoneNumber)
                                if (sim.slotIndex >= 0) add("SIM ${sim.slotIndex + 1}")
                            }.joinToString(" • ")
                            Text(
                                text = sub,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TextButton(onClick = { renamingSim = sim }) {
                            Text(stringResource(R.string.rename))
                        }
                    }
                }
            }

            // ================= SIP ACCOUNTS =================
            item(key = "sip_header", contentType = "section_header") {
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SectionHeader(
                        title = stringResource(R.string.section_sip_accounts),
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onReconnectAllSip) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(20.dp))
                    }
                    FilledTonalButton(
                        onClick = {
                            editingSip = null
                            isCreatingSip = true
                        }
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.add))
                    }
                }
                Spacer(Modifier.height(6.dp))
                if (sipAccounts.isEmpty()) {
                    Text(
                        text = stringResource(R.string.accounts_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }
            }

            items(sipAccounts, key = { "sip_${it.id}" }, contentType = { "sip_card" }) { acc ->
                val status = statuses[acc.id]
                val state = status?.state ?: RegistrationState.UNREGISTERED
                val statusColor = when (state) {
                    RegistrationState.REGISTERED -> Color(0xFF34A853)
                    RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                    RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                    RegistrationState.UNREGISTERED -> MaterialTheme.colorScheme.outline
                }

                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(statusColor)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = acc.effectiveLabel,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (acc.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(acc.domain)) {
                                        Spacer(Modifier.width(6.dp))
                                        Surface(
                                            shape = CircleShape,
                                            color = MaterialTheme.colorScheme.tertiaryContainer
                                        ) {
                                            Text(
                                                text = if (acc.useEmbeddedTailscale) "tsnet" else "Tailnet",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                    if (acc.mediaEncryption != SipMediaEncryption.NONE) {
                                        Spacer(Modifier.width(6.dp))
                                        Surface(
                                            shape = CircleShape,
                                            color = MaterialTheme.colorScheme.primaryContainer
                                        ) {
                                            Text(
                                                text = acc.mediaEncryption.shortLabel,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = if (acc.requiresPolicyReview) stringResource(R.string.edit_account_title)
                                    else "${acc.username}@${acc.domain}:${acc.port} (${acc.transport.label})",
                                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Switch(
                                checked = acc.enabled,
                                enabled = !acc.requiresPolicyReview,
                                onCheckedChange = { onToggleSipAccount(acc, it) }
                            )
                        }

                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val detailText = buildString {
                                append(stringResource(state.labelRes))
                                if (!status?.detail.isNullOrBlank()) {
                                    append(" • ")
                                    append(status!!.detail)
                                }
                            }
                            Text(
                                text = detailText,
                                style = MaterialTheme.typography.labelSmall,
                                color = statusColor,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            IconButton(
                                onClick = {
                                    editingSip = acc
                                    isCreatingSip = true
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Edit,
                                    contentDescription = stringResource(R.string.edit),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(
                                onClick = { onDeleteSipAccount(acc.id) },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Delete,
                                    contentDescription = stringResource(R.string.delete),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            // ================= STRICT CALL ROUTING =================
            item(key = "strict_routing", contentType = "settings_block") {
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
                    SectionHeader(title = stringResource(R.string.routing_section_title))
                }
                Spacer(Modifier.height(8.dp))

                SettingSwitchRow(
                    title = stringResource(R.string.emergency_sim_title),
                    subtitle = stringResource(R.string.emergency_sim_subtitle),
                    checked = settings.forceEmergencyViaSim,
                    onCheckedChange = { enable ->
                        if (enable) onSetForceEmergencyViaSim(true) else showEmergencyConfirm = true
                    }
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
                            selected = settings.listTapBehavior == behavior,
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
                            selected = settings.dialpadCallButtonMode == mode,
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
                SettingSwitchRow(
                    title = stringResource(R.string.open_dialpad_on_start_title),
                    subtitle = stringResource(R.string.open_dialpad_on_start_subtitle),
                    checked = settings.openDialpadOnStart,
                    onCheckedChange = onSetOpenDialpadOnStart
                )
            }

            // ================= APPEARANCE & AUDIO =================
            item(key = "appearance_audio", contentType = "settings_block") {
                Spacer(Modifier.height(14.dp))
                HorizontalDivider()
                Spacer(Modifier.height(14.dp))

                SectionHeader(title = stringResource(R.string.appearance_section_title))
                Spacer(Modifier.height(8.dp))

                Text(
                    text = stringResource(R.string.theme_title),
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
                        ThemeMode.SYSTEM to R.string.theme_system,
                        ThemeMode.LIGHT to R.string.theme_light,
                        ThemeMode.DARK to R.string.theme_dark,
                        ThemeMode.OLED_BLACK to R.string.theme_oled
                    )
                    themes.forEach { (mode, labelRes) ->
                        FilterChip(
                            selected = settings.themeMode == mode,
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
                            selected = settings.dialpadSkin == skin,
                            onClick = { onSetDialpadSkin(skin) },
                            label = { Text(stringResource(labelRes)) }
                        )
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Spacer(Modifier.height(6.dp))
                    SettingSwitchRow(
                        title = stringResource(R.string.dynamic_color_title),
                        subtitle = stringResource(R.string.dynamic_color_subtitle),
                        checked = settings.dynamicColor,
                        onCheckedChange = onSetDynamicColor
                    )
                }

                Spacer(Modifier.height(8.dp))

                SettingSwitchRow(
                    title = stringResource(R.string.custom_ringback_title),
                    subtitle = stringResource(R.string.custom_ringback_subtitle),
                    checked = settings.customRingbackEnabled,
                    onCheckedChange = { enabled ->
                        if (enabled && settings.customRingbackPath.isNullOrBlank()) {
                            audioPickerLauncher.launch(arrayOf("audio/*"))
                        } else {
                            onSetCustomRingbackEnabled(enabled)
                        }
                    }
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { audioPickerLauncher.launch(arrayOf("audio/*")) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.MusicNote, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = settings.customRingbackName?.let {
                                stringResource(R.string.custom_ringback_pick, it)
                            } ?: stringResource(R.string.custom_ringback_none),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!settings.customRingbackPath.isNullOrBlank()) {
                        TextButton(onClick = onResetCustomRingback) {
                            Text(stringResource(R.string.reset))
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))

                OutlinedButton(
                    onClick = { audioCodecsForDialog = onLoadAudioCodecs() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.GraphicEq, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.audio_codecs_title))
                }

                Spacer(Modifier.height(6.dp))

                SettingSwitchRow(
                    title = stringResource(R.string.auto_start_title),
                    subtitle = stringResource(R.string.auto_start_subtitle),
                    checked = settings.autoStartSipOnBoot,
                    onCheckedChange = onSetAutoStartSip
                )

                SettingSwitchRow(
                    title = stringResource(R.string.glyph_title),
                    subtitle = stringResource(R.string.glyph_subtitle),
                    checked = settings.nothingGlyphEnabled,
                    onCheckedChange = onSetGlyphEnabled
                )

                Spacer(Modifier.height(10.dp))

                // Prominent FAQ, Privacy & Open-Source Stack Card
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { showFaq = true }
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
                TextButton(onClick = { showSipLogs = !showSipLogs }) {
                    Text(if (showSipLogs) "SIP Log ▲" else "SIP Log ▼")
                }
            }

            // Lazy SIP Log panel: subscribes to sipLogsFlow ONLY when expanded
            if (showSipLogs) {
                item(key = "sip_log_panel", contentType = "sip_logs") {
                    SipLogPanel(
                        sipLogsFlow = sipLogsFlow,
                        sipLoggingEnabledFlow = sipLoggingEnabledFlow,
                        onSetSipLoggingEnabled = onSetSipLoggingEnabled,
                        onClearSipLogs = onClearSipLogs
                    )
                }
            }
        }
    }

    // SIM Rename Dialog
    renamingSim?.let { sim ->
        var text by remember(sim.id) { mutableStateOf(sim.customName) }
        AlertDialog(
            onDismissRequest = { renamingSim = null },
            title = { Text(stringResource(R.string.sim_rename_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = sim.systemLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text(stringResource(R.string.sim_rename_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    onRenameSim(sim.id, text)
                    renamingSim = null
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                Row {
                    if (sim.customName.isNotBlank()) {
                        TextButton(onClick = {
                            onRenameSim(sim.id, "")
                            renamingSim = null
                        }) {
                            Text(stringResource(R.string.reset))
                        }
                    }
                    TextButton(onClick = { renamingSim = null }) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        )
    }

    // Strict Emergency Disable Warning Dialog
    if (showEmergencyConfirm) {
        AlertDialog(
            onDismissRequest = { showEmergencyConfirm = false },
            icon = {
                Icon(
                    Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text(stringResource(R.string.emergency_disable_warning_title)) },
            text = { Text(stringResource(R.string.emergency_disable_warning_body)) },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    onClick = {
                        onSetForceEmergencyViaSim(false)
                        showEmergencyConfirm = false
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showEmergencyConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    // SIP Account Editor Dialog
    if (isCreatingSip) {
        SipAccountEditorDialog(
            existing = editingSip,
            onSave = { account ->
                onSaveSipAccount(account)
                isCreatingSip = false
                editingSip = null
            },
            onDismiss = {
                isCreatingSip = false
                editingSip = null
            }
        )
    }

    // Embedded Tailscale Settings Dialog
    if (showEmbeddedTsConfig) {
        var hostname by remember { mutableStateOf(settings.embeddedTailscaleHostname) }
        var authKey by remember { mutableStateOf(currentTailscaleAuthKey) }
        var controlUrl by remember { mutableStateOf(settings.embeddedTailscaleControlUrl) }
        var showKey by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showEmbeddedTsConfig = false },
            title = { Text(stringResource(R.string.ts_embedded_config_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = hostname,
                        onValueChange = { hostname = it },
                        label = { Text(stringResource(R.string.ts_embedded_hostname_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = authKey,
                        onValueChange = { authKey = it },
                        label = { Text(stringResource(R.string.ts_embedded_auth_key_hint)) },
                        singleLine = true,
                        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showKey = !showKey }) {
                                Icon(
                                    imageVector = if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = null
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = controlUrl,
                        onValueChange = { controlUrl = it },
                        label = { Text(stringResource(R.string.ts_embedded_control_url_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    onConfigureEmbeddedTailscale(hostname, authKey, controlUrl)
                    showEmbeddedTsConfig = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                Row {
                    if (embeddedTailscaleStatus.state == EmbeddedTailscaleState.RUNNING) {
                        TextButton(onClick = {
                            onLogoutEmbeddedTailscale()
                            showEmbeddedTsConfig = false
                        }) {
                            Text(
                                stringResource(R.string.ts_embedded_logout),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    TextButton(onClick = { showEmbeddedTsConfig = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        )
    }

    // UnifiedPush / Direct ntfy Configuration Dialog
    if (showPushConfig) {
        val distributors = remember { UnifiedPushProtocol.discoverDistributors(context) }
        var mode by remember { mutableStateOf(settings.pushMode) }
        var selectedDistributor by remember {
            mutableStateOf(
                settings.pushDistributorPackage.ifBlank {
                    distributors.firstOrNull()?.packageName.orEmpty()
                }
            )
        }
        var ntfyServer by remember { mutableStateOf(settings.pushNtfyServerUrl.ifBlank { "https://ntfy.sh" }) }
        var ntfyTopic by remember {
            mutableStateOf(
                settings.pushNtfyTopic.ifBlank { PushConfigHelper.generateRandomTopic() }
            )
        }
        var ntfyToken by remember { mutableStateOf(app.sipAccountRepository.getNtfyAuthToken()) }
        var showNtfyToken by remember { mutableStateOf(false) }
        var rfc8599 by remember { mutableStateOf(settings.pushRfc8599Enabled) }
        var webPush by remember { mutableStateOf(settings.pushWebPushEncrypted) }

        val previewEndpoint = when (mode) {
            PushMode.UNIFIED_PUSH -> settings.pushUnifiedEndpoint
            PushMode.DIRECT_NTFY -> PushConfigHelper.buildDirectNtfyEndpoint(ntfyServer, ntfyTopic)
        }

        AlertDialog(
            onDismissRequest = { showPushConfig = false },
            title = { Text(stringResource(R.string.push_config_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.push_config_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = mode == PushMode.UNIFIED_PUSH,
                            onClick = { mode = PushMode.UNIFIED_PUSH },
                            label = { Text(stringResource(R.string.push_mode_unified)) }
                        )
                        FilterChip(
                            selected = mode == PushMode.DIRECT_NTFY,
                            onClick = { mode = PushMode.DIRECT_NTFY },
                            label = { Text(stringResource(R.string.push_mode_direct_ntfy)) }
                        )
                    }

                    if (mode == PushMode.UNIFIED_PUSH) {
                        Text(
                            text = stringResource(R.string.push_distributor_label),
                            style = MaterialTheme.typography.labelMedium
                        )
                        if (distributors.isEmpty()) {
                            Text(
                                text = stringResource(R.string.push_no_distributors),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        } else {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                distributors.forEach { dist ->
                                    FilterChip(
                                        selected = selectedDistributor == dist.packageName,
                                        onClick = { selectedDistributor = dist.packageName },
                                        label = { Text(dist.label, maxLines = 1) }
                                    )
                                }
                            }
                        }
                    } else {
                        OutlinedTextField(
                            value = ntfyServer,
                            onValueChange = { ntfyServer = it },
                            label = { Text(stringResource(R.string.push_ntfy_server_hint)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = ntfyTopic,
                            onValueChange = { ntfyTopic = PushConfigHelper.sanitizeNtfyTopic(it) },
                            label = { Text(stringResource(R.string.push_ntfy_topic_hint)) },
                            singleLine = true,
                            trailingIcon = {
                                IconButton(onClick = { ntfyTopic = PushConfigHelper.generateRandomTopic() }) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = null)
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = ntfyToken,
                            onValueChange = { ntfyToken = it },
                            label = { Text(stringResource(R.string.push_ntfy_token_hint)) },
                            singleLine = true,
                            visualTransformation = if (showNtfyToken) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showNtfyToken = !showNtfyToken }) {
                                    Icon(
                                        imageVector = if (showNtfyToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = null
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    if (previewEndpoint.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = previewEndpoint,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        textDirection = TextDirection.Ltr
                                    ),
                                    modifier = Modifier.weight(1f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                IconButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        val shared = if (mode == PushMode.UNIFIED_PUSH && webPush) {
                                            WebPushCrypto.subscriptionJson(previewEndpoint, app.sipAccountRepository.getOrCreateWebPushKeys())
                                        } else {
                                            previewEndpoint
                                        }
                                        cm.setPrimaryClip(ClipData.newPlainText("Push Endpoint", shared))
                                        Toast.makeText(context, R.string.push_endpoint_copied, Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }

                    SettingSwitchRow(
                        title = stringResource(R.string.push_rfc8599_title),
                        subtitle = stringResource(R.string.push_rfc8599_subtitle),
                        checked = rfc8599,
                        onCheckedChange = { rfc8599 = it }
                    )

                    if (mode == PushMode.UNIFIED_PUSH) {
                        SettingSwitchRow(
                            title = stringResource(R.string.push_webpush_title),
                            subtitle = stringResource(R.string.push_webpush_subtitle),
                            checked = webPush,
                            onCheckedChange = { webPush = it }
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val prevDist = settings.pushDistributorPackage
                    if (mode == PushMode.UNIFIED_PUSH && prevDist.isNotBlank() && prevDist != selectedDistributor) {
                        app.pushNotificationManager.unregisterUnifiedPushIfNeeded(prevDist)
                    }
                    app.settingsRepository.setPushMode(mode)
                    if (mode == PushMode.UNIFIED_PUSH) {
                        app.settingsRepository.setPushDistributorPackage(selectedDistributor)
                    } else {
                        app.settingsRepository.setPushNtfyConfig(ntfyServer, ntfyTopic)
                        app.sipAccountRepository.setNtfyAuthToken(ntfyToken)
                    }
                    app.settingsRepository.setPushRfc8599Enabled(rfc8599)
                    app.settingsRepository.setPushWebPushEncrypted(webPush)
                    if (settings.pushEnabled) {
                        SipForegroundService.start(context)
                        app.pushNotificationManager.startOrUpdate()
                    }
                    app.callCoordinator.syncSipAccounts(sipAccounts)
                    showPushConfig = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showPushConfig = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    // SIP Audio Codecs Dialog
    audioCodecsForDialog?.let { initialCodecs ->
        AudioCodecsDialog(
            initialCodecs = initialCodecs,
            onSave = { updated ->
                onSaveAudioCodecs(updated.map { AudioCodecPreference(it.key, it.enabled || it.isMandatoryFallback) })
                audioCodecsForDialog = null
            },
            onDismiss = { audioCodecsForDialog = null }
        )
    }

    // FAQ & Privacy Dialog
    if (showFaq) {
        AlertDialog(
            onDismissRequest = { showFaq = false },
            title = { Text(stringResource(R.string.faq_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    FaqEntry(R.string.faq_q1, R.string.faq_a1)
                    FaqEntry(R.string.faq_q2, R.string.faq_a2)
                    FaqEntry(R.string.faq_q3, R.string.faq_a3)
                    FaqEntry(R.string.faq_q4, R.string.faq_a4)
                    FaqEntry(R.string.faq_q5, R.string.faq_a5)
                    FaqEntry(R.string.faq_q6, R.string.faq_a6)
                }
            },
            confirmButton = {
                TextButton(onClick = { showFaq = false }) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
}

@Composable
private fun SipLogPanel(
    sipLogsFlow: StateFlow<List<String>>,
    sipLoggingEnabledFlow: StateFlow<Boolean>,
    onSetSipLoggingEnabled: (Boolean) -> Unit,
    onClearSipLogs: () -> Unit
) {
    val context = LocalContext.current
    val sipLogs by sipLogsFlow.collectAsState()
    val loggingEnabled by sipLoggingEnabledFlow.collectAsState()
    val lines = remember(sipLogs) { if (sipLogs.isEmpty()) listOf("—") else sipLogs.asReversed() }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.sip_log_toggle),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = loggingEnabled,
                        onCheckedChange = onSetSipLoggingEnabled
                    )
                }
                if (sipLogs.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = onClearSipLogs,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.sip_log_clear), style = MaterialTheme.typography.labelMedium)
                        }
                        TextButton(
                            onClick = {
                                val header = "EvenSteven ${org.evensteven.phone.BuildConfig.VERSION_NAME} (API ${Build.VERSION.SDK_INT})"
                                val payload = (listOf(header) + sipLogs).joinToString("\n")
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("EvenSteven SIP Log", payload))
                                Toast.makeText(context, R.string.sip_log_copied, Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.sip_log_copy), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            lines.forEach { logLine ->
                Text(
                    text = logLine,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
    )
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(10.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun FaqEntry(qRes: Int, aRes: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = stringResource(qRes),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = stringResource(aRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SipAccountEditorDialog(
    existing: SipAccount?,
    onSave: (SipAccount) -> Unit,
    onDismiss: () -> Unit
) {
    var preset by remember(existing) { mutableStateOf(existing?.preset ?: ProviderPreset.LOCAL_PBX) }
    var displayName by remember(existing) { mutableStateOf(existing?.displayName ?: "") }
    var username by remember(existing) { mutableStateOf(existing?.username ?: "") }
    var password by remember(existing) { mutableStateOf(existing?.password ?: "") }
    var domain by remember(existing) { mutableStateOf(existing?.domain ?: preset.defaultDomain) }
    var port by remember(existing) { mutableStateOf((existing?.port ?: preset.defaultPort).toString()) }
    val review = existing?.requiresPolicyReview == true
    var transport by remember(existing) {
        mutableStateOf(if (review) null else existing?.transport ?: preset.defaultTransport)
    }
    var authUsername by remember(existing) { mutableStateOf(existing?.authUsername ?: "") }
    var outboundProxy by remember(existing) { mutableStateOf(existing?.outboundProxy ?: "") }
    var useEmbeddedTailscale by remember(existing) { mutableStateOf(existing?.useEmbeddedTailscale ?: false) }
    var mediaEncryption by remember(existing) {
        mutableStateOf(if (review) null else existing?.mediaEncryption ?: SipMediaEncryption.NONE)
    }
    var mediaEncryptionMandatory by remember(existing) { mutableStateOf(existing?.mediaEncryptionMandatory ?: false) }
    var showPassword by remember(existing) { mutableStateOf(false) }
    var providerMenuExpanded by remember { mutableStateOf(false) }
    var encryptionMenuExpanded by remember { mutableStateOf(false) }

    val selectedProviderLabel = if (preset.nameRes != null) {
        stringResource(preset.nameRes!!)
    } else if (preset.regionTag.isNotEmpty()) {
        "${preset.brandName} (${preset.regionTag})"
    } else {
        preset.brandName
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (existing == null) R.string.new_account_title else R.string.edit_account_title
                )
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (existing == null) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = selectedProviderLabel,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.provider_label)) },
                            trailingIcon = {
                                Icon(
                                    imageVector = if (providerMenuExpanded) Icons.Rounded.ArrowDropUp else Icons.Rounded.ArrowDropDown,
                                    contentDescription = null
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .clickable { providerMenuExpanded = true }
                        )
                        DropdownMenu(
                            expanded = providerMenuExpanded,
                            onDismissRequest = { providerMenuExpanded = false }
                        ) {
                            ProviderPreset.entries.forEach { p ->
                                val itemLabel = if (p.nameRes != null) {
                                    stringResource(p.nameRes)
                                } else if (p.regionTag.isNotEmpty()) {
                                    "${p.brandName} (${p.regionTag})"
                                } else {
                                    p.brandName
                                }
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = itemLabel,
                                            fontWeight = if (preset == p) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (preset == p) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                        )
                                    },
                                    onClick = {
                                        preset = p
                                        if (p.defaultDomain.isNotEmpty()) domain = p.defaultDomain
                                        port = p.defaultPort.toString()
                                        if (!review) transport = p.defaultTransport
                                        useEmbeddedTailscale = (p == ProviderPreset.TAILSCALE_PBX)
                                        if (displayName.isBlank() && p != ProviderPreset.CUSTOM) {
                                            displayName = p.brandName
                                        }
                                        providerMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text(stringResource(R.string.account_name_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(stringResource(R.string.username_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.password_hint)) },
                    singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                imageVector = if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = null
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = domain,
                        onValueChange = { domain = it },
                        label = { Text(stringResource(R.string.server_hint)) },
                        singleLine = true,
                        modifier = Modifier.weight(2f)
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter { ch -> ch in '0'..'9' } },
                        label = { Text(stringResource(R.string.port_hint)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }

                Text(stringResource(R.string.transport_label), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SipTransport.entries.forEach { t ->
                        FilterChip(
                            selected = transport == t,
                            onClick = {
                                transport = t
                                if (port == "5060" || port == "5061") port = t.defaultPort.toString()
                            },
                            label = { Text(t.label) }
                        )
                    }
                }

                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = mediaEncryption?.let { stringResource(it.labelRes) }.orEmpty(),
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.media_encryption_label)) },
                        trailingIcon = {
                            Icon(
                                imageVector = if (encryptionMenuExpanded) Icons.Rounded.ArrowDropUp else Icons.Rounded.ArrowDropDown,
                                contentDescription = null
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .clickable { encryptionMenuExpanded = true }
                    )
                    DropdownMenu(
                        expanded = encryptionMenuExpanded,
                        onDismissRequest = { encryptionMenuExpanded = false }
                    ) {
                        SipMediaEncryption.entries.forEach { enc ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(enc.labelRes),
                                        fontWeight = if (mediaEncryption == enc) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (mediaEncryption == enc) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                onClick = {
                                    mediaEncryption = enc
                                    if (enc == SipMediaEncryption.NONE) {
                                        mediaEncryptionMandatory = false
                                    }
                                    encryptionMenuExpanded = false
                                }
                            )
                        }
                    }
                }
                if (mediaEncryption != null && mediaEncryption != SipMediaEncryption.NONE) {
                    SettingSwitchRow(
                        title = stringResource(R.string.media_encryption_mandatory_title),
                        subtitle = stringResource(R.string.media_encryption_mandatory_subtitle),
                        checked = mediaEncryptionMandatory,
                        onCheckedChange = { mediaEncryptionMandatory = it }
                    )
                }

                OutlinedTextField(
                    value = authUsername,
                    onValueChange = { authUsername = it },
                    label = { Text(stringResource(R.string.auth_user_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = outboundProxy,
                    onValueChange = { outboundProxy = it },
                    label = { Text(stringResource(R.string.outbound_proxy_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                SettingSwitchRow(
                    title = stringResource(R.string.sip_use_embedded_ts_title),
                    subtitle = stringResource(R.string.sip_use_embedded_ts_subtitle),
                    checked = useEmbeddedTailscale,
                    onCheckedChange = { useEmbeddedTailscale = it }
                )
            }
        },
        confirmButton = {
            val valid = username.isNotBlank() && domain.isNotBlank() &&
                transport != null && mediaEncryption != null
            Button(
                enabled = valid,
                onClick = {
                    val selectedTransport = transport ?: return@Button
                    val selectedMedia = mediaEncryption ?: return@Button
                    val parsedPort = port.toIntOrNull()?.coerceIn(1, 65535) ?: selectedTransport.defaultPort
                    val acc = (existing ?: SipAccount(
                        displayName = "",
                        username = "",
                        password = "",
                        domain = ""
                    )).copy(
                        displayName = displayName.trim().ifBlank { domain.trim() },
                        username = username.trim(),
                        authUsername = authUsername.trim(),
                        password = password,
                        domain = domain.trim(),
                        port = parsedPort,
                        outboundProxy = outboundProxy.trim(),
                        transport = selectedTransport,
                        preset = preset,
                        useEmbeddedTailscale = useEmbeddedTailscale,
                        mediaEncryption = selectedMedia,
                        requiresPolicyReview = false,
                        mediaEncryptionMandatory = mediaEncryptionMandatory && selectedMedia != SipMediaEncryption.NONE
                    )
                    onSave(acc)
                }
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
private fun AudioCodecsDialog(
    initialCodecs: List<AudioCodecInfo>,
    onSave: (List<AudioCodecInfo>) -> Unit,
    onDismiss: () -> Unit
) {
    var codecs by remember(initialCodecs) { mutableStateOf(initialCodecs) }
    val enabledCount = codecs.count { it.enabled }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.audio_codecs_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.audio_codecs_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                if (codecs.isEmpty()) {
                    Text(
                        text = stringResource(R.string.audio_codecs_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    codecs.forEachIndexed { index, codec ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = codec.displayTitle,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = codec.displaySubtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        if (index > 0) {
                                            val next = codecs.toMutableList()
                                            val item = next.removeAt(index)
                                            next.add(index - 1, item)
                                            codecs = next
                                        }
                                    },
                                    enabled = index > 0,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.ArrowUpward,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        if (index < codecs.lastIndex) {
                                            val next = codecs.toMutableList()
                                            val item = next.removeAt(index)
                                            next.add(index + 1, item)
                                            codecs = next
                                        }
                                    },
                                    enabled = index < codecs.lastIndex,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.ArrowDownward,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                Switch(
                                    checked = if (codec.isMandatoryFallback) true else codec.enabled,
                                    enabled = !codec.isMandatoryFallback,
                                    onCheckedChange = { checked ->
                                        if (codec.isMandatoryFallback) return@Switch
                                        if (!checked && enabledCount <= 1) return@Switch
                                        codecs = codecs.toMutableList().also { list ->
                                            list[index] = codec.copy(enabled = checked)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(codecs) },
                enabled = codecs.isNotEmpty()
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
