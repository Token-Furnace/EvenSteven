package org.evensteven.phone.voicemail

import android.annotation.SuppressLint
import android.os.Bundle
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.text.format.DateUtils
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.ui.theme.EvenStevenTheme

/** Visual voicemail: the notice before turning it on, then the message list. */
class VoicemailActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val voicemail = VisualVoicemail.get(this)
        setContent {
            val settings by EvenStevenApp.instance.settingsRepository.settings.collectAsState()
            EvenStevenTheme(themeMode = settings.themeMode, dynamicColor = settings.dynamicColor) {
                Surface(Modifier.fillMaxSize()) {
                    VoicemailScreen(voicemail, Modifier.safeDrawingPadding(), voicemail::retrySetup)
                }
            }
        }
    }
}

/** Report only the framework's selection. It does not prove delivery of a carrier SMS. */
internal fun waitingVoicemailPackage(
    state: VoicemailState,
    activeCarrierId: (Int) -> Int?,
    selectedPackage: (Int) -> String?,
): String? {
    if (state.phase != VoicemailPhase.WAITING_FOR_CARRIER) return null
    val subId = state.subscriptionId
    return try {
        val carrierId = activeCarrierId(subId) ?: return "unavailable"
        if (voicemailCarrierFor(carrierId) == null) return "unavailable"
        selectedPackage(subId) ?: "null"
    } catch (_: RuntimeException) {
        "unavailable"
    }
}

@SuppressLint("MissingPermission")
@Composable
internal fun VoicemailScreen(
    voicemail: VisualVoicemail,
    modifier: Modifier,
    retrySetup: (VoicemailState) -> RetryIssue?,
) {
    // Capture the exact snapshot reviewed by the user, including the subscription.
    val state = voicemail.store.state.collectAsState().value
    LaunchedEffect(state.phase, state.subscriptionId, state.requestedAtMs) {
        val app = voicemail.appContext
        val result = withContext(Dispatchers.IO) {
            waitingVoicemailPackage(
                voicemail.store.state.value,
                { app.getSystemService(SubscriptionManager::class.java).getActiveSubscriptionInfo(it)?.carrierId },
                { app.getSystemService(TelephonyManager::class.java).createForSubscriptionId(it).visualVoicemailPackageName },
            )
        }
        if (result != null) Log.i("EsVoicemail", "framework VVM package=$result")
    }
    val transcripts by voicemail.transcripts.state.collectAsState()
    LaunchedEffect(Unit) { voicemail.transcripts.check() }
    val player = remember { VoicemailPlayer(voicemail.appContext) }
    var playing by remember { mutableStateOf<Long?>(null) }
    var playFailed by remember { mutableStateOf(false) }
    var loudspeaker by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SavedVoicemail?>(null) }
    var reviewing by remember(state) { mutableStateOf(false) }
    var retryIssue by remember(state) { mutableStateOf<RetryIssue?>(null) }
    var turningOff by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { player.stop() } }

    LazyColumn(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text(stringResource(R.string.vvm_title), style = MaterialTheme.typography.headlineSmall) }
        state.problem?.takeIf { it != VoicemailProblem.NOT_ENCRYPTED }?.let { problem ->
            item {
                Text(
                    stringResource(problemText(problem)),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("vvm_problem"),
                )
            }
        }
        retryIssue?.let { issue ->
            item {
                val message = when (issue) {
                    RetryIssue.STALE -> R.string.vvm_retry_changed
                    RetryIssue.NOT_DEFAULT -> R.string.vvm_problem_not_default
                    RetryIssue.SIM_UNAVAILABLE -> R.string.vvm_retry_sim
                    RetryIssue.AMBIGUOUS -> R.string.vvm_retry_multiple
                }
                Text(stringResource(message), Modifier.testTag("vvm_retry_issue"), color = MaterialTheme.colorScheme.error)
            }
        }
        when (state.phase) {
            VoicemailPhase.OFF -> item { TurnOnNotice(voicemail, state.mobileDataOnly) }
            VoicemailPhase.WAITING_FOR_CARRIER -> item {
                Waiting(
                    state, voicemail.samsungVoicemailAppPresent(),
                    onRetry = { reviewing = true },
                    onCancel = { turningOff = true },
                )
            }
            VoicemailPhase.READY -> {
                if (state.problem == VoicemailProblem.LOGIN_REFUSED) {
                    item {
                        Button(
                            onClick = { reviewing = true },
                            enabled = !state.syncing,
                            modifier = Modifier.testTag("vvm_set_up_again"),
                        ) { Text(stringResource(R.string.vvm_set_up_again)) }
                    }
                }
                if (state.mailboxFull) {
                    item {
                        Text(
                            stringResource(R.string.vvm_mailbox_full, state.mailboxUsed, state.mailboxLimit),
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("vvm_mailbox_full"),
                        )
                    }
                }
                if (state.problem == VoicemailProblem.NOT_ENCRYPTED) {
                    item { NotEncryptedWarning(voicemail, state.mobileDataOnly) }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { voicemail.refresh() }, enabled = !state.syncing, modifier = Modifier.testTag("vvm_refresh")) {
                            Text(stringResource(if (state.syncing) R.string.vvm_checking else R.string.vvm_refresh))
                        }
                        OutlinedButton(onClick = { turningOff = true }, modifier = Modifier.testTag("vvm_turn_off")) { Text(stringResource(R.string.vvm_turn_off)) }
                    }
                }
                if (voicemail.samsungVoicemailAppPresent()) {
                    item { Text(stringResource(R.string.vvm_samsung), Modifier.testTag("vvm_samsung")) }
                }
                if (state.problem != VoicemailProblem.NOT_ENCRYPTED) {
                    item { SwitchLine(R.string.vvm_mobile_only, state.mobileDataOnly, voicemail::useMobileDataOnly) }
                }
            }
        }
        if (state.phase == VoicemailPhase.READY ||
            (state.phase == VoicemailPhase.WAITING_FOR_CARRIER && state.messages.isNotEmpty())
        ) {
            item { SwitchLine(R.string.vvm_loudspeaker, loudspeaker) { loudspeaker = it } }
            if (playFailed) item { Text(stringResource(R.string.vvm_play_failed), color = MaterialTheme.colorScheme.error) }
            val rows = state.messages.filter { it.uid !in state.pendingDelete || it.uid in state.undoWindows }
            if (rows.isEmpty() && state.lastSyncAtMs > 0) item { Text(stringResource(R.string.vvm_empty)) }
            items(rows, key = { it.uid }) { message ->
                val window = state.undoWindows[message.uid]
                if (window != null) {
                    UndoRow(message) { voicemail.undoDelete(message.uid, window) }
                    return@items
                }
                MessageCard(
                    message = message,
                    transcript = message.audioFile?.let(transcripts::get),
                    playing = playing == message.uid,
                    onPlay = {
                        val file = voicemail.store.audio(message)
                        playFailed = file == null
                        if (file != null) {
                            playing = message.uid
                            player.play(file, loudspeaker) { ok ->
                                playing = null
                                playFailed = !ok
                                if (ok) voicemail.markHeard(message.uid)
                            }
                        }
                    },
                    onStop = { player.stop(); playing = null },
                    onDelete = { deleting = message },
                )
            }
        }
    }

    if (reviewing) {
        AlertDialog(
            onDismissRequest = { reviewing = false },
            text = {
                Text(
                    stringResource(R.string.vvm_retry_notice, providerName(voicemail, state.subscriptionId)),
                    Modifier.testTag("vvm_retry_notice"),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (reviewing) {
                            reviewing = false
                            retryIssue = retrySetup(state)
                        }
                    },
                    modifier = Modifier.testTag("vvm_retry_confirm"),
                ) { Text(stringResource(R.string.vvm_retry_send)) }
            },
            dismissButton = {
                TextButton(onClick = { reviewing = false }, modifier = Modifier.testTag("vvm_retry_cancel")) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    deleting?.let { message ->
        ConfirmDialog(R.string.vvm_delete_question, R.string.vvm_delete, onDismiss = { deleting = null }) {
            if (playing == message.uid) { player.stop(); playing = null }
            voicemail.requestDelete(message.uid)
        }
    }
    if (turningOff) {
        ConfirmDialog(R.string.vvm_turn_off_question, R.string.vvm_turn_off, onDismiss = { turningOff = false }) {
            player.stop()
            playing = null
            voicemail.turnOff()
        }
    }
}

@Composable
private fun TurnOnNotice(voicemail: VisualVoicemail, mobileDataOnly: Boolean) {
    val sim = remember { voicemail.supportedSim() }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (sim == null) {
            Text(stringResource(R.string.vvm_not_supported))
            return@Column
        }
        Text(stringResource(R.string.vvm_notice_text, providerName(voicemail, sim.first)))
        if (sim.second.warnBeforeActivation) {
            Text(stringResource(R.string.vvm_not_encrypted_text))
            SwitchLine(R.string.vvm_mobile_only, mobileDataOnly, voicemail::useMobileDataOnly)
        }
        Button(onClick = voicemail::turnOn, modifier = Modifier.testTag("vvm_turn_on")) {
            Text(stringResource(R.string.vvm_turn_on))
        }
    }
}

@Composable
private fun providerName(voicemail: VisualVoicemail, subId: Int): String =
    remember(subId) { voicemail.providerName(subId) } ?: stringResource(R.string.vvm_your_provider)

/** Shown only after the server itself offered no encryption, and before any login is sent. */
@Composable
private fun NotEncryptedWarning(voicemail: VisualVoicemail, mobileDataOnly: Boolean) {
    Card(Modifier.fillMaxWidth().testTag("vvm_not_encrypted")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.vvm_not_encrypted_title), fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.vvm_not_encrypted_text))
            SwitchLine(R.string.vvm_mobile_only, mobileDataOnly, voicemail::useMobileDataOnly)
            Button(onClick = voicemail::acceptUnencrypted, modifier = Modifier.testTag("vvm_continue")) { Text(stringResource(R.string.vvm_continue)) }
        }
    }
}

internal val VoicemailState.mailboxFull: Boolean
    get() = phase == VoicemailPhase.READY && mailboxLimit > 0 && mailboxUsed >= mailboxLimit

internal fun waitingText(late: Boolean, samsungApp: Boolean): Int = when {
    !late -> R.string.vvm_waiting
    samsungApp -> R.string.vvm_no_reply_samsung
    else -> R.string.vvm_no_reply
}

@Composable
private fun Waiting(state: VoicemailState, samsungApp: Boolean, onRetry: () -> Unit, onCancel: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.requestedAtMs) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val late = now - state.requestedAtMs > REPLY_WAIT_MS
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(waitingText(late, samsungApp)), Modifier.testTag("vvm_waiting"))
        if (late) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRetry, modifier = Modifier.testTag("vvm_send_again")) { Text(stringResource(R.string.vvm_send_again)) }
                OutlinedButton(onClick = onCancel, modifier = Modifier.testTag("vvm_cancel_setup")) { Text(stringResource(R.string.vvm_turn_off)) }
            }
        }
    }
}

@Composable
private fun UndoRow(message: SavedVoicemail, onUndo: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.vvm_deleted))
            Text(message.caller ?: stringResource(R.string.vvm_unknown_caller), style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = onUndo, modifier = Modifier.testTag("vvm_undo")) {
            Text(stringResource(R.string.vvm_undo))
        }
    }
}

@Composable
private fun MessageCard(
    message: SavedVoicemail,
    transcript: VoicemailTranscript?,
    playing: Boolean,
    onPlay: () -> Unit,
    onStop: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(Modifier.fillMaxWidth().testTag("vvm_message")) {
        Column(Modifier.padding(12.dp)) {
            Text(
                message.caller ?: stringResource(R.string.vvm_unknown_caller),
                fontWeight = if (message.heard) FontWeight.Normal else FontWeight.Bold,
            )
            val time = DateUtils.getRelativeTimeSpanString(message.receivedAtMs)
            val length = DateUtils.formatElapsedTime(message.durationSeconds.toLong())
            val heard = stringResource(if (message.heard) R.string.vvm_heard else R.string.vvm_new)
            Text("$time · $length · $heard", style = MaterialTheme.typography.bodySmall)
            when (transcript?.status) {
                TranscriptStatus.MAKING -> Text(stringResource(R.string.vvm_transcript_making))
                TranscriptStatus.TEXT -> Text(transcript.text, Modifier.testTag("vvm_transcript"))
                TranscriptStatus.NO_SPEECH -> Text(stringResource(R.string.vvm_transcript_none))
                TranscriptStatus.FAILED, null -> Unit
            }
            if (message.audioFile == null) Text(stringResource(R.string.vvm_no_audio))
            Row {
                if (message.audioFile != null) {
                    TextButton(onClick = if (playing) onStop else onPlay, modifier = Modifier.testTag("vvm_play")) {
                        Text(stringResource(if (playing) R.string.vvm_stop else R.string.vvm_play))
                    }
                }
                TextButton(onClick = onDelete, modifier = Modifier.testTag("vvm_delete")) {
                    Text(stringResource(R.string.vvm_delete))
                }
            }
        }
    }
}

@Composable
private fun SwitchLine(label: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            modifier = if (label == R.string.vvm_mobile_only) {
                Modifier.testTag("vvm_mobile_only")
            } else {
                Modifier.testTag("vvm_loudspeaker")
            },
        )
    }
}

@Composable
private fun ConfirmDialog(question: Int, action: Int, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(question)) },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm() }, modifier = Modifier.testTag("vvm_confirm")) {
                Text(stringResource(action))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("vvm_cancel")) { Text(stringResource(android.R.string.cancel)) } },
    )
}

private fun problemText(problem: VoicemailProblem): Int = when (problem) {
    VoicemailProblem.NOT_DEFAULT_DIALER -> R.string.vvm_problem_not_default
    VoicemailProblem.SIM_NOT_FOUND -> R.string.vvm_not_supported
    VoicemailProblem.TEXT_NOT_SENT -> R.string.vvm_problem_text_not_sent
    VoicemailProblem.NOT_SUBSCRIBED -> R.string.vvm_problem_not_subscribed
    VoicemailProblem.BLOCKED -> R.string.vvm_problem_blocked
    VoicemailProblem.CLIENT_NOT_ACCEPTED -> R.string.vvm_problem_client
    VoicemailProblem.MAILBOX_NOT_SET_UP -> R.string.vvm_problem_mailbox
    VoicemailProblem.CARRIER_ERROR,
    VoicemailProblem.INCOMPLETE_REPLY -> R.string.vvm_problem_carrier
    VoicemailProblem.NO_MOBILE_NETWORK -> R.string.vvm_problem_mobile
    VoicemailProblem.CONNECTION -> R.string.vvm_problem_connection
    VoicemailProblem.LOGIN_REFUSED -> R.string.vvm_problem_login
    VoicemailProblem.NOT_ENCRYPTED -> R.string.vvm_not_encrypted_title
}

private const val REPLY_WAIT_MS = 60_000L
