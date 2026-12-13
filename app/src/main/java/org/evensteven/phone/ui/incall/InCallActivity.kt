package org.evensteven.phone.ui.incall

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMerge
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.HeadsetMic
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.SwapCalls
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.focusGroup
import kotlinx.coroutines.delay
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.service.CallActionReceiver
import org.evensteven.phone.ui.theme.EvenStevenTheme
import java.util.Locale

/**
 * Unified Google Pixel Phone (Material You) In-Call UI for both GSM/CDMA and SIP calls.
 * Manages lock-screen wake and smart proximity-sensor screen blanking.
 */
class InCallActivity : ComponentActivity() {

    private var proximityWakeLock: PowerManager.WakeLock? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        configureLockScreenFlags()
        handleActionIntent(intent)

        setContent {
            val app = EvenStevenApp.instance
            val settings by app.settingsRepository.settings.collectAsState()
            val callState by app.callCoordinator.callState.collectAsState()
            var showKeypad by remember { mutableStateOf(false) }

            val primary = callState.primaryCall
            var pendingCameraAction by remember { mutableStateOf<(() -> Unit)?>(null) }
            val cameraPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission()
            ) { granted ->
                val action = pendingCameraAction
                pendingCameraAction = null
                if (granted) action?.invoke()
            }

            fun runWithCameraPermission(action: () -> Unit) {
                if (ContextCompat.checkSelfPermission(this@InCallActivity, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    action()
                } else {
                    pendingCameraAction = action
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }

            LaunchedEffect(primary) {
                if (primary == null) {
                    if (org.evensteven.phone.BuildConfig.DEBUG) {
                        Log.i("EvenStevenCallUi", "finishing: primaryCall became null")
                    }
                    app.callCoordinator.setSipVideoWindows(null, null)
                    releaseProximityLock()
                    finish()
                }
            }

            // Smart proximity sensor lock: active only when on earpiece during live/dialing audio call and keypad closed
            LaunchedEffect(primary?.phase, primary?.audioRoute, primary?.isVideoCall, showKeypad) {
                val shouldLockProximity = primary != null &&
                    !showKeypad &&
                    !primary.isVideoCall &&
                    primary.audioRoute == AudioRoute.EARPIECE &&
                    primary.phase in setOf(
                        CallPhase.DIALING,
                        CallPhase.RINGING,
                        CallPhase.INCOMING,
                        CallPhase.CONNECTING,
                        CallPhase.ACTIVE,
                        CallPhase.ON_HOLD
                    )
                if (shouldLockProximity) acquireProximityLock() else releaseProximityLock()
            }

            EvenStevenTheme(
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor
            ) {
                if (primary != null) {
                    PixelInCallScreen(
                        call = primary,
                        secondary = callState.secondaryCall,
                        isOled = settings.themeMode == ThemeMode.OLED_BLACK,
                        showKeypad = showKeypad,
                        onToggleKeypad = { showKeypad = !showKeypad },
                        onAnswer = {
                            app.callCoordinator.answerCurrentOrById(
                                primary.callId,
                                primary.transportType,
                                withVideo = false
                            )
                        },
                        onAnswerVideo = {
                            runWithCameraPermission {
                                app.callCoordinator.answerCurrentOrById(
                                    primary.callId,
                                    primary.transportType,
                                    withVideo = true
                                )
                            }
                        },
                        onDecline = { app.callCoordinator.declineCurrentOrById(primary.callId, primary.transportType) },
                        onHangup = { app.callCoordinator.hangupCurrentOrById(primary.callId, primary.transportType) },
                        onToggleMute = { app.callCoordinator.toggleMute() },
                        onToggleHold = { app.callCoordinator.toggleHold() },
                        onToggleVideo = {
                            if (primary.localVideoEnabled) {
                                app.callCoordinator.toggleSipVideo()
                            } else {
                                runWithCameraPermission { app.callCoordinator.toggleSipVideo() }
                            }
                        },
                        onRespondVideoUpgrade = { accept ->
                            if (accept) {
                                runWithCameraPermission { app.callCoordinator.respondToRemoteVideoUpgrade(true) }
                            } else {
                                app.callCoordinator.respondToRemoteVideoUpgrade(false)
                            }
                        },
                        onSwitchCamera = { app.callCoordinator.switchSipCamera() },
                        onBindVideoWindows = { remote, preview ->
                            app.callCoordinator.setSipVideoWindows(remote, preview)
                        },
                        onVerifyZrtp = { verified -> app.callCoordinator.verifyZrtpSas(verified) },
                        onLoadSipCallStats = { callId -> app.callCoordinator.getSipCallStats(callId) },
                        onSwap = { app.callCoordinator.swapCalls() },
                        onMerge = { app.callCoordinator.mergeConference() },
                        onSelectAudioRoute = { app.callCoordinator.selectAudioRoute(it) },
                        onSendDtmf = { app.callCoordinator.sendDtmf(it) }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleActionIntent(intent)
    }

    override fun onDestroy() {
        EvenStevenApp.instance.callCoordinator.setSipVideoWindows(null, null)
        releaseProximityLock()
        super.onDestroy()
    }

    private fun handleActionIntent(intent: Intent?) {
        if (intent?.action == CallActionReceiver.ACTION_ANSWER) {
            val callId = intent.getStringExtra(CallActionReceiver.EXTRA_CALL_ID)
            val transport = intent.getStringExtra(CallActionReceiver.EXTRA_TRANSPORT)?.let {
                runCatching { CallTransportType.valueOf(it) }.getOrNull()
            }
            EvenStevenApp.instance.callCoordinator.answerCurrentOrById(callId, transport)
        }
    }

    private fun configureLockScreenFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun acquireProximityLock() {
        runCatching {
            if (proximityWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                    proximityWakeLock = pm.newWakeLock(
                        PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                        "EvenSteven:Proximity"
                    ).apply { setReferenceCounted(false) }
                }
            }
            if (proximityWakeLock?.isHeld == false) {
                proximityWakeLock?.acquire(60 * 60 * 1000L)
            }
        }
    }

    private fun releaseProximityLock() {
        runCatching {
            if (proximityWakeLock?.isHeld == true) {
                proximityWakeLock?.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
            }
        }
    }
}

@Composable
private fun PixelInCallScreen(
    call: UnifiedCallInfo,
    secondary: SecondaryCallInfo?,
    isOled: Boolean,
    showKeypad: Boolean,
    onToggleKeypad: () -> Unit,
    onAnswer: () -> Unit,
    onAnswerVideo: () -> Unit,
    onDecline: () -> Unit,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleHold: () -> Unit,
    onToggleVideo: () -> Unit,
    onRespondVideoUpgrade: (Boolean) -> Unit,
    onSwitchCamera: () -> Unit,
    onBindVideoWindows: (remote: Any?, preview: Any?) -> Unit,
    onVerifyZrtp: (Boolean) -> Unit,
    onLoadSipCallStats: (String) -> SipCallStatsSnapshot?,
    onSwap: () -> Unit,
    onMerge: () -> Unit,
    onSelectAudioRoute: (AudioRoute) -> Unit,
    onSendDtmf: (Char) -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current
    var showAudioDialog by remember { mutableStateOf(false) }
    var showZrtpDialog by remember { mutableStateOf(false) }
    var showStatsDialog by remember { mutableStateOf(false) }
    var liveStats by remember(call.callId) { mutableStateOf<SipCallStatsSnapshot?>(null) }

    LaunchedEffect(showStatsDialog, call.callId) {
        if (showStatsDialog && call.transportType == CallTransportType.SIP) {
            while (true) {
                liveStats = onLoadSipCallStats(call.callId)
                delay(1000L)
            }
        }
    }
    var dtmfTyped by remember(call.callId) { mutableStateOf("") }
    var remoteTextureView by remember { mutableStateOf<TextureView?>(null) }
    var previewTextureView by remember { mutableStateOf<TextureView?>(null) }

    val showVideoStage = call.transportType == CallTransportType.SIP &&
        call.phase != CallPhase.INCOMING &&
        (call.localVideoEnabled || call.remoteVideoEnabled)

    LaunchedEffect(showVideoStage, remoteTextureView, previewTextureView) {
        if (showVideoStage) {
            onBindVideoWindows(remoteTextureView, previewTextureView)
        } else {
            onBindVideoWindows(null, null)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onBindVideoWindows(null, null)
        }
    }

    val photoBitmap = remember(call.contactPhotoUri) {
        call.contactPhotoUri?.let { uriStr ->
            runCatching {
                context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }

    val backgroundModifier = if (isOled) {
        Modifier.background(Color.Black)
    } else {
        Modifier.background(
            Brush.verticalGradient(
                colors = listOf(
                    MaterialTheme.colorScheme.surfaceContainerHigh,
                    MaterialTheme.colorScheme.surface,
                    MaterialTheme.colorScheme.surfaceContainerLowest
                )
            )
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(backgroundModifier)
    ) {
        if (showVideoStage) {
            // Full-screen remote video surface
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { remoteTextureView = it }
                },
                modifier = Modifier.fillMaxSize()
            )
            // Subtle top/bottom scrim so overlays remain readable over bright video
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.55f),
                                Color.Transparent,
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.65f)
                            )
                        )
                    )
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top Line & Quality Badge (SIM vs SIP clearly distinguished)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (call.transportType == CallTransportType.CELLULAR) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (call.transportType == CallTransportType.CELLULAR) {
                                Icons.Rounded.SimCard
                            } else {
                                Icons.Rounded.AlternateEmail
                            },
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = if (call.transportType == CallTransportType.CELLULAR) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            }
                        )
                        Spacer(Modifier.width(6.dp))
                        val prefix = if (call.transportType == CallTransportType.CELLULAR) "SIM" else "SIP"
                        Text(
                            text = "$prefix • ${call.lineLabel}",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (call.transportType == CallTransportType.CELLULAR) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (call.detailBadge.isNotBlank()) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest
                    ) {
                        Text(
                            text = call.detailBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }

                if (call.transportType == CallTransportType.SIP && call.mediaEncryption != SipMediaEncryption.NONE) {
                    val isVerified = call.encryptionVerified
                    val encBg = if (isVerified) Color(0xFF1E8E3E) else Color(0xFFE37400)
                    Surface(
                        shape = CircleShape,
                        color = encBg.copy(alpha = 0.22f),
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(enabled = call.mediaEncryption == SipMediaEncryption.ZRTP && call.zrtpSasToken.isNotBlank()) {
                                showZrtpDialog = true
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (isVerified) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                contentDescription = null,
                                tint = encBg,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = call.mediaEncryption.shortLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = encBg
                            )
                        }
                    }
                }

                if (call.transportType == CallTransportType.SIP && call.phase != CallPhase.INCOMING) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable { showStatsDialog = true }
                    ) {
                        Box(
                            modifier = Modifier.padding(6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = stringResource(R.string.call_stats_title),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // ZRTP SAS verification prompt banner
            if (call.transportType == CallTransportType.SIP &&
                call.mediaEncryption == SipMediaEncryption.ZRTP &&
                call.zrtpSasToken.isNotBlank() &&
                !call.encryptionVerified &&
                call.phase == CallPhase.ACTIVE
            ) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xFFE37400).copy(alpha = 0.20f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { showZrtpDialog = true }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.LockOpen,
                            contentDescription = null,
                            tint = Color(0xFFE37400),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.zrtp_sas_banner, call.zrtpSasToken),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { showZrtpDialog = true }) {
                            Text(stringResource(R.string.zrtp_verify_action))
                        }
                    }
                }
            }

            // Incoming remote video upgrade banner during active audio call
            if (call.transportType == CallTransportType.SIP &&
                call.phase == CallPhase.ACTIVE &&
                call.incomingVideoOffer
            ) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.Videocam,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.video_upgrade_request),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { onRespondVideoUpgrade(false) }) {
                            Text(stringResource(R.string.decline))
                        }
                        TextButton(onClick = { onRespondVideoUpgrade(true) }) {
                            Text(stringResource(R.string.answer))
                        }
                    }
                }
            }

            // Secondary / Held Call Banner (Swap / Merge)
            if (secondary != null) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .clickable { onSwap() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = secondary.remoteName.ifBlank { secondary.remoteNumber },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${stringResource(secondary.phase.labelRes)} • ${secondary.lineLabel}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = onSwap) {
                            Icon(Icons.Rounded.SwapCalls, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.swap))
                        }
                    }
                }
            }

            Spacer(Modifier.height(if (showKeypad) 8.dp else 28.dp))

            // Caller Identity (compacts cleanly when DTMF keypad is open on small screens)
            Text(
                text = call.remoteName.ifBlank { call.remoteNumber },
                style = if (showKeypad) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Normal,
                textAlign = TextAlign.Center,
                maxLines = if (showKeypad) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface
            )

            if (!showKeypad && call.remoteNumber.isNotBlank() && call.remoteNumber != call.remoteName) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = call.remoteNumber,
                    style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.height(if (showKeypad) 4.dp else 8.dp))

            // Isolated timer composable so 500ms ticks don't recompose avatar/controls
            CallStatusTimerText(
                callId = call.callId,
                phase = call.phase,
                connectedAtMs = call.connectedAtMs
            )

            if (!showKeypad) {
                if (showVideoStage) {
                    Spacer(Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))

                    // Centered Pixel Avatar with subtle pulsing ring while connecting/ringing
                    val isPulsing = call.phase in setOf(
                        CallPhase.DIALING,
                        CallPhase.RINGING,
                        CallPhase.INCOMING,
                        CallPhase.CONNECTING
                    )
                    val pulseTransition = rememberInfiniteTransition(label = "ringPulse")
                    val pulseScale by pulseTransition.animateFloat(
                        initialValue = 1f,
                        targetValue = if (isPulsing) 1.14f else 1f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(durationMillis = 1000),
                            repeatMode = RepeatMode.Reverse
                        ),
                        label = "pulseScale"
                    )

                    Box(contentAlignment = Alignment.Center) {
                        if (isPulsing) {
                            Box(
                                modifier = Modifier
                                    .size(156.dp)
                                    .scale(pulseScale)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(136.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (photoBitmap != null) {
                                    Image(
                                        bitmap = photoBitmap,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    val displayLabel = call.remoteName.trim()
                                    val looksLikeUriOrNumber = displayLabel.isBlank() ||
                                        displayLabel.startsWith("sip:", ignoreCase = true) ||
                                        displayLabel.startsWith("sips:", ignoreCase = true) ||
                                        displayLabel.contains('@') ||
                                        displayLabel.none { it.isLetter() }
                                    val letterInitial = if (looksLikeUriOrNumber) {
                                        null
                                    } else {
                                        displayLabel.firstOrNull { it.isLetter() }?.uppercaseChar()?.toString()
                                    }
                                    if (letterInitial != null) {
                                        Text(
                                            text = letterInitial,
                                            fontSize = 54.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Person,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(64.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.weight(1f))
                }
            } else {
                Spacer(Modifier.height(12.dp))
                // In-call DTMF Keypad Overlay
                if (dtmfTyped.isNotEmpty()) {
                    Text(
                        text = dtmfTyped,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                InCallDtmfKeypad(
                    onDigit = { ch ->
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        dtmfTyped += ch
                        onSendDtmf(ch)
                    }
                )
                Spacer(Modifier.weight(1f))
            }

            // ================= BOTTOM CONTROLS (PIXEL MATERIAL YOU) =================
            if (call.phase == CallPhase.INCOMING) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (call.transportType == CallTransportType.SIP && call.incomingVideoOffer) {
                        Button(
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onAnswerVideo()
                            },
                            shape = RoundedCornerShape(32.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(58.dp)
                        ) {
                            Icon(Icons.Rounded.Videocam, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.answer_with_video),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    IncomingCallButtons(
                        onDecline = {
                            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            onDecline()
                        },
                        onAnswer = {
                            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            onAnswer()
                        }
                    )
                }
            } else {
                // Pixel-style rounded control deck
                Surface(
                    shape = RoundedCornerShape(32.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            PixelControlTile(
                                icon = Icons.Rounded.Dialpad,
                                label = stringResource(R.string.keypad),
                                active = showKeypad,
                                onClick = onToggleKeypad
                            )
                            PixelControlTile(
                                icon = if (call.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                label = stringResource(R.string.mute),
                                active = call.isMuted,
                                onClick = onToggleMute
                            )
                            PixelControlTile(
                                icon = audioRouteIcon(call.audioRoute),
                                label = stringResource(call.audioRoute.labelRes),
                                active = call.audioRoute != AudioRoute.EARPIECE,
                                onClick = {
                                    if (call.availableRoutes.size > 2) {
                                        showAudioDialog = true
                                    } else {
                                        val next = if (call.audioRoute == AudioRoute.SPEAKER) {
                                            AudioRoute.EARPIECE
                                        } else {
                                            AudioRoute.SPEAKER
                                        }
                                        onSelectAudioRoute(next)
                                    }
                                }
                            )
                            if (call.canMerge) {
                                PixelControlTile(
                                    icon = Icons.AutoMirrored.Rounded.CallMerge,
                                    label = stringResource(R.string.merge),
                                    active = false,
                                    onClick = onMerge
                                )
                            } else {
                                PixelControlTile(
                                    icon = if (call.isOnHold) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                    label = stringResource(if (call.isOnHold) R.string.resume else R.string.hold),
                                    active = call.isOnHold,
                                    enabled = call.canHold,
                                    onClick = onToggleHold
                                )
                            }
                        }

                        if (call.transportType == CallTransportType.SIP) {
                            Spacer(Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                PixelControlTile(
                                    icon = if (call.localVideoEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                                    label = stringResource(R.string.video),
                                    active = call.localVideoEnabled,
                                    enabled = call.phase == CallPhase.ACTIVE || call.phase == CallPhase.CONNECTING,
                                    onClick = onToggleVideo
                                )
                                if (call.localVideoEnabled && call.canSwitchCamera) {
                                    PixelControlTile(
                                        icon = Icons.Rounded.Cameraswitch,
                                        label = stringResource(R.string.switch_camera),
                                        active = false,
                                        onClick = onSwitchCamera
                                    )
                                } else {
                                    Spacer(Modifier.weight(1f))
                                }
                                Spacer(Modifier.weight(2f))
                            }
                        }

                        Spacer(Modifier.height(18.dp))

                        // Iconic Pixel Red Pill Hang-Up Button
                        HangupButton(
                            onHangup = {
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onHangup()
                            }
                        )
                    }
                }
            }
        }

        // Local camera PiP preview overlay (top-end) when local video is active
        if (showVideoStage && call.localVideoEnabled) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color.Black,
                shadowElevation = 8.dp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 64.dp, end = 16.dp)
                    .size(width = 104.dp, height = 148.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable(enabled = call.canSwitchCamera) { onSwitchCamera() }
            ) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).also { previewTextureView = it }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    if (showZrtpDialog && call.zrtpSasToken.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { showZrtpDialog = false },
            icon = {
                Icon(
                    imageVector = if (call.encryptionVerified) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                    contentDescription = null
                )
            },
            title = { Text(stringResource(R.string.zrtp_dialog_title)) },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.zrtp_dialog_body),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = call.zrtpSasToken,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 4.sp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onVerifyZrtp(true)
                        showZrtpDialog = false
                    }
                ) {
                    Text(stringResource(R.string.zrtp_verify_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        onVerifyZrtp(false)
                        showZrtpDialog = false
                    }
                ) {
                    Text(stringResource(R.string.zrtp_verify_reject))
                }
            }
        )
    }

    if (showStatsDialog && call.transportType == CallTransportType.SIP) {
        val st = liveStats
        AlertDialog(
            onDismissRequest = { showStatsDialog = false },
            icon = { Icon(Icons.Rounded.Info, contentDescription = null) },
            title = { Text(stringResource(R.string.call_stats_title)) },
            text = {
                if (st == null) {
                    Text(
                        text = stringResource(R.string.call_stats_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (st.remotePeer.isNotBlank()) {
                            CallStatRow(stringResource(R.string.call_stats_peer), st.remotePeer)
                        }
                        if (st.sipCallId.isNotBlank()) {
                            CallStatRow("Call-ID", st.sipCallId)
                        }
                        val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
                        val decimal = java.text.NumberFormat.getNumberInstance(locale).apply {
                            minimumFractionDigits = 1
                            maximumFractionDigits = 1
                        }
                        val integer = java.text.NumberFormat.getIntegerInstance(locale)
                        val percent = java.text.NumberFormat.getPercentInstance(locale).apply {
                            minimumFractionDigits = 1
                            maximumFractionDigits = 1
                        }
                        val codecText = if (st.audioSampleRateHz > 0) {
                            "${st.audioCodec} (${st.audioSampleRateHz} Hz)"
                        } else st.audioCodec
                        CallStatRow(stringResource(R.string.call_stats_audio), codecText)
                        if (st.videoCodec.isNotBlank()) {
                            CallStatRow(stringResource(R.string.call_stats_video), st.videoCodec)
                        }
                        CallStatRow(stringResource(R.string.media_encryption_label), st.encryption)
                        CallStatRow(
                            "RX",
                            stringResource(
                                R.string.call_stats_traffic,
                                decimal.format(st.downloadKbps),
                                integer.format(st.packetsRecv),
                                percent.format(st.lossRateRxPercent / 100.0)
                            )
                        )
                        CallStatRow(
                            "TX",
                            stringResource(
                                R.string.call_stats_traffic,
                                decimal.format(st.uploadKbps),
                                integer.format(st.packetsSent),
                                percent.format(st.lossRateTxPercent / 100.0)
                            )
                        )
                        if (st.discardedPackets > 0) {
                            CallStatRow(stringResource(R.string.call_stats_discarded), integer.format(st.discardedPackets))
                        }
                        CallStatRow(stringResource(R.string.call_stats_jitter), String.format(locale, "%.1f ms", st.jitterMs))
                        CallStatRow("RTT", String.format(locale, "%.1f ms", st.roundTripMs))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showStatsDialog = false }) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }

    if (showAudioDialog) {
        AlertDialog(
            onDismissRequest = { showAudioDialog = false },
            title = { Text(stringResource(R.string.audio_route_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    call.availableRoutes.forEach { route ->
                        val selected = route == call.audioRoute
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    onSelectAudioRoute(route)
                                    showAudioDialog = false
                                }
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    this.selected = selected
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(audioRouteIcon(route), contentDescription = null)
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = stringResource(route.labelRes),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showAudioDialog = false }) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
}


@Composable
internal fun IncomingCallButtons(
    onDecline: () -> Unit,
    onAnswer: () -> Unit
) {
Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(16.dp)
) {
    Button(
        onClick = onDecline,
        shape = RoundedCornerShape(32.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFFD93025),
            contentColor = Color.White
        ),
        modifier = Modifier
            .weight(1f)
            .height(64.dp)
    ) {
        Icon(Icons.Rounded.CallEnd, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(R.string.decline),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }

    Button(
        onClick = onAnswer,
        shape = RoundedCornerShape(32.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFF1E8E3E),
            contentColor = Color.White
        ),
        modifier = Modifier
            .weight(1f)
            .height(64.dp)
    ) {
        Icon(Icons.Rounded.Call, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(R.string.answer),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}}

@Composable
internal fun HangupButton(onHangup: () -> Unit) {
    Button(
        onClick = onHangup,
        shape = RoundedCornerShape(32.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFFD93025),
            contentColor = Color.White
        ),
        modifier = Modifier
            .fillMaxWidth(0.56f)
            .height(60.dp)
    ) {
        Icon(
            Icons.Rounded.CallEnd,
            contentDescription = stringResource(R.string.hangup),
            modifier = Modifier.size(28.dp)
        )
    }}

/**
 * Equal-width control tile. Tiles share the row via weight(1f) instead of a fixed width, so
 * 4 tiles never overflow on 360–393dp screens (fixed 78dp tiles needed 392dp and got pushed
 * out of alignment). Label has a fixed single-line height so icons stay on one baseline.
 */
@Composable
internal fun RowScope.PixelControlTile(
    icon: ImageVector,
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.weight(1f)
    ) {
        Surface(
            shape = CircleShape,
            color = when {
                !enabled -> MaterialTheme.colorScheme.surfaceContainer
                active -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.surfaceContainerHighest
            },
            modifier = Modifier
                .size(58.dp)
                .clip(CircleShape)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    toggleableState = if (active) ToggleableState.On else ToggleableState.Off
                    if (!enabled) disabled()
                }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = when {
                        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        active -> MaterialTheme.colorScheme.surface
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.size(26.dp)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CallStatusTimerText(
    callId: String,
    phase: CallPhase,
    connectedAtMs: Long
) {
    var elapsedSec by remember(callId, connectedAtMs) { mutableLongStateOf(0L) }

    LaunchedEffect(phase, connectedAtMs) {
        if (connectedAtMs > 0L && (phase == CallPhase.ACTIVE || phase == CallPhase.ON_HOLD)) {
            while (true) {
                elapsedSec = ((System.currentTimeMillis() - connectedAtMs) / 1000L).coerceAtLeast(0L)
                delay(500L)
            }
        } else {
            elapsedSec = 0L
        }
    }

    val statusLine = when {
        phase == CallPhase.ACTIVE && connectedAtMs > 0L -> formatDuration(elapsedSec)
        phase == CallPhase.ON_HOLD && connectedAtMs > 0L ->
            "${stringResource(R.string.phase_on_hold)} • ${formatDuration(elapsedSec)}"
        else -> stringResource(phase.labelRes)
    }
    Text(
        text = statusLine,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Medium,
        color = if (phase == CallPhase.ON_HOLD) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.primary
        }
    )
}

@Composable
internal fun InCallDtmfKeypad(onDigit: (Char) -> Unit) {
    val rows = listOf(
        listOf('1', '2', '3'),
        listOf('4', '5', '6'),
        listOf('7', '8', '9'),
        listOf('*', '0', '#')
    )
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            rows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    row.forEach { ch ->
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .clickable { onDigit(ch) }
                                .semantics {
                                    role = Role.Button
                                    contentDescription = ch.toString()
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = ch.toString(),
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CallStatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                textDirection = TextDirection.Ltr
            ),
            textAlign = TextAlign.End,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

private fun audioRouteIcon(route: AudioRoute): ImageVector = when (route) {
    AudioRoute.EARPIECE -> Icons.Rounded.PhoneInTalk
    AudioRoute.SPEAKER -> Icons.AutoMirrored.Rounded.VolumeUp
    AudioRoute.BLUETOOTH -> Icons.Rounded.BluetoothAudio
    AudioRoute.WIRED_HEADSET -> Icons.Rounded.HeadsetMic
}

private fun formatDuration(sec: Long): String {
    val hrs = sec / 3600
    val mins = (sec % 3600) / 60
    val rem = sec % 60
    return if (hrs > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hrs, mins, rem)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, rem)
    }
}
