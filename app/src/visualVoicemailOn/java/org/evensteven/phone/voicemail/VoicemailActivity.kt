package org.evensteven.phone.voicemail

import android.annotation.SuppressLint
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.ContactsContract
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.text.format.DateUtils
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.npucaption.NpuCaptionModel
import org.evensteven.phone.service.npucaption.NpuCpuAbility
import org.evensteven.phone.service.npucaption.NpuModelPack
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.evensteven.phone.service.npucaption.NpuModelProvisioner
import org.evensteven.phone.ui.settings.NpuCaptionDownloadStatus
import org.evensteven.phone.ui.settings.NpuCaptionSettingsSection
import org.evensteven.phone.ui.theme.EvenStevenTheme

/** Visual voicemail: the notice before turning it on, then the message list. */
class VoicemailActivity : ComponentActivity() {
    private val screen by viewModels<VoicemailScreenModel>()
    private var asked by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val voicemail = VisualVoicemail.get(this)
        if (savedInstanceState == null) asked = intent.getStringExtra(EXTRA_OPEN)
        setContent {
            val settings by EvenStevenApp.instance.settingsRepository.settings.collectAsState()
            EvenStevenTheme(themeMode = settings.themeMode, dynamicColor = settings.dynamicColor) {
                Surface(Modifier.fillMaxSize()) {
                    VoicemailScreen(voicemail, Modifier.safeDrawingPadding(), voicemail::retrySetup, screen.player, asked) { asked = null }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        asked = intent.getStringExtra(EXTRA_OPEN)
    }

    override fun onStart() {
        super.onStart()
        VisualVoicemail.get(this).notice.screen(open = true)
    }

    override fun onStop() {
        super.onStop()
        VisualVoicemail.get(this).notice.screen(open = false)
        // Nobody listens to a message behind another app; turning the phone is no reason to stop.
        if (!isChangingConfigurations) screen.player.pause()
    }

    companion object {
        /** The message a notice is about, by its [SavedVoicemail.key]. */
        const val EXTRA_OPEN = "message"
    }
}

/** Keeps the message playing while the screen is built again, as after turning the phone. */
class VoicemailScreenModel(app: Application) : AndroidViewModel(app) {
    val player = VoicemailPlayer(app)
    override fun onCleared() = player.close()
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
    player: VoicemailPlayer,
    /** A message to open at once; [onAsked] is told when that was done. */
    asked: String? = null,
    onAsked: () -> Unit = {},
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
    val playback by player.state.collectAsState()
    var deleting by remember { mutableStateOf<SavedVoicemail?>(null) }
    var reviewing by remember(state) { mutableStateOf(false) }
    var retryIssue by remember(state) { mutableStateOf<RetryIssue?>(null) }
    // The phase the question was asked in: a carrier reply that arrives meanwhile withdraws the question.
    var turningOff by remember { mutableStateOf<VoicemailPhase?>(null) }
    // The SIM the setup guide is open for.
    var guideFor by rememberSaveable { mutableStateOf<Int?>(null) }
    // Turned off later, the help must not come back by itself.
    if (state.phase == VoicemailPhase.READY && guideFor != null) LaunchedEffect(Unit) { guideFor = null }
    // Kept here, because the notice leaves the screen while the help is open.
    var chosenSim by rememberSaveable { mutableStateOf<Int?>(null) }
    var openKey by rememberSaveable { mutableStateOf<String?>(null) }
    val rows = state.messages.filter { it.uid !in state.pendingDelete || it.uid in state.undoWindows }
    val listed = rows.filter { it.uid !in state.undoWindows }
    val callers by rememberCallers(remember(rows) { rows.mapNotNullTo(mutableSetOf()) { it.caller } }, state.subscriptionId)
    val actions = rememberActions(voicemail, player) { deleting = it }
    val place = rememberLazyListState()
    // A new message appears above the others; whoever looks at the top of the list sees it.
    var newest by rememberSaveable { mutableStateOf(rows.firstOrNull()?.key) }
    LaunchedEffect(rows.firstOrNull()?.key) {
        val arrived = rows.firstOrNull()?.key != newest
        newest = rows.firstOrNull()?.key
        if (arrived && place.firstVisibleItemIndex <= HEADER_ROWS) place.animateScrollToItem(0)
    }

    if (asked != null) LaunchedEffect(asked) {
        if (listed.any { it.key == asked }) openKey = asked
        onAsked()
    }
    val open = openKey?.takeIf { key -> listed.any { it.key == key } }
    if (openKey != null && open == null) LaunchedEffect(Unit) { player.stop(); openKey = null }
    if (open != null) {
        fun close() {
            player.stop()
            openKey = null
        }
        BackHandler(onBack = ::close)
        VoicemailDetailScreen(
            listed, open, { player.stop(); openKey = it }, ::close, callers, transcripts, playback, actions, modifier,
        )
    } else if (guideFor != null && state.phase != VoicemailPhase.READY) {
        // Once the inbox is there, it is shown instead of the help.
        BackHandler { guideFor = null }
        SetupGuideScreen(voicemail, guideFor!!, onClose = { guideFor = null }, modifier)
    } else {
        VoicemailList(
            voicemail, state, rows, callers, transcripts, retryIssue, place, modifier,
            onOpen = { openKey = it }, onReview = { reviewing = true }, onTurnOff = { turningOff = state.phase },
            onShowGuide = { guideFor = it }, chosenSim = chosenSim, onChooseSim = { chosenSim = it },
        )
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
            if (playback.key == message.key) player.stop()
            voicemail.requestDelete(message.key)
        }
    }
    turningOff?.let { asked ->
        if (state.phase != asked) {
            LaunchedEffect(asked) { turningOff = null }
        } else {
            ConfirmDialog(R.string.vvm_turn_off_question, R.string.vvm_turn_off, onDismiss = { turningOff = null }) {
                if (voicemail.turnOff(asked)) player.stop()
            }
        }
    }
}

@Composable
private fun rememberActions(voicemail: VisualVoicemail, player: VoicemailPlayer, onDelete: (SavedVoicemail) -> Unit): VoicemailActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(voicemail, player, context) {
        VoicemailActions(
            play = { message, from ->
                val now = player.state.value
                when {
                    now.key != message.key -> player.play(message.key, voicemail.store.audio(message), from ?: 0) { ok ->
                        if (ok) voicemail.markHeard(message.key)
                    }
                    else -> {
                        from?.let(player::seekTo)
                        player.resume()
                    }
                }
            },
            pause = player::pause,
            seek = player::seekTo,
            output = player::useOutput,
            dial = { VoicemailShare.dialpad(context, it) },
            message = { VoicemailShare.message(context, it) },
            addContact = { number ->
                VoicemailShare.open(
                    context,
                    Intent(Intent.ACTION_INSERT_OR_EDIT).setType(ContactsContract.Contacts.CONTENT_ITEM_TYPE)
                        .putExtra(ContactsContract.Intents.Insert.PHONE, number),
                )
            },
            copy = { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(context.getString(R.string.vvm_title), it)) },
            shareText = { VoicemailShare.text(context, it) },
            shareRecording = { message ->
                scope.launch {
                    val source = voicemail.store.audio(message) ?: return@launch
                    withContext(Dispatchers.IO) { VoicemailShare.recording(context, source) }?.let { VoicemailShare.open(context, it) }
                }
            },
            delete = onDelete,
        )
    }
}

/** Everything about the service on top, then one card per message. */
@Composable
private fun VoicemailList(
    voicemail: VisualVoicemail,
    state: VoicemailState,
    rows: List<SavedVoicemail>,
    callers: Map<String, VoicemailCaller>,
    transcripts: Map<String, VoicemailTranscript>,
    retryIssue: RetryIssue?,
    place: LazyListState,
    modifier: Modifier,
    onOpen: (String) -> Unit,
    onReview: () -> Unit,
    onTurnOff: () -> Unit,
    onShowGuide: (Int) -> Unit,
    chosenSim: Int?,
    onChooseSim: (Int) -> Unit,
) {
    LazyColumn(modifier.padding(16.dp), place, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.vvm_title), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                val unheard = rows.count { !it.heard && it.uid !in state.undoWindows }
                if (unheard > 0) Text(stringResource(R.string.vvm_new_count, unheard), Modifier.testTag("vvm_new_count"), color = MaterialTheme.colorScheme.primary)
            }
        }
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
            VoicemailPhase.OFF -> item { TurnOnNotice(voicemail, state.mobileDataOnly, chosenSim, onChooseSim, onShowGuide) }
            VoicemailPhase.WAITING_FOR_CARRIER -> item {
                Waiting(
                    state, voicemail.samsungVoicemailAppPresent(),
                    onRetry = onReview,
                    onCancel = onTurnOff,
                    onShowGuide = onShowGuide,
                )
            }
            VoicemailPhase.READY -> {
                if (state.problem == VoicemailProblem.LOGIN_REFUSED) {
                    item {
                        Button(
                            onClick = onReview,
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
                        OutlinedButton(onClick = onTurnOff, modifier = Modifier.testTag("vvm_turn_off")) { Text(stringResource(R.string.vvm_turn_off)) }
                    }
                }
                // One question at a time.
                if (state.problem != VoicemailProblem.NOT_ENCRYPTED) item { TranscriptDownloadRow(voicemail) }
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
            // Not while the first list is still to come, or waits for an answer to the question above.
            if (rows.isEmpty() && state.lastSyncAtMs > 0 && !state.syncing && state.problem == null) {
                item { Text(stringResource(R.string.vvm_empty)) }
            }
            items(rows, key = { it.uid }) { message ->
                val window = state.undoWindows[message.uid]
                val caller = message.caller?.let { callers[it] ?: VoicemailCaller(number = it) } ?: VoicemailCaller()
                if (window != null) {
                    UndoRow(caller) { voicemail.undoDelete(message.uid, window) }
                } else {
                    MessageCard(message, caller, message.audioFile?.let(transcripts::get)) { onOpen(message.key) }
                }
            }
        }
    }
}

/** What this phone needs to show voicemail as text: null when nothing is missing or it cannot be done here. */
private fun missingSpeechPack(context: Context): NpuModelPack? {
    when (LiveCaptionsSupport.state.value) {
        LiveCaptionsSupport.State.UNKNOWN -> return null
        LiveCaptionsSupport.State.SUPPORTED -> return NpuModelPacks.selected().takeIf { !NpuCaptionModel.mayLoad(context, it) }
        LiveCaptionsSupport.State.UNSUPPORTED -> Unit
    }
    val pack = NpuModelPacks.PARAKEET_CPU
    return pack.takeIf {
        NpuCpuAbility.cheapFacts(context) && NpuCpuAbility.load(context, pack).able && !NpuCpuAbility.modelReady(context, pack)
    }
}

/** Offers the download that voicemail text needs, once; the texts then appear by themselves. */
@Composable
private fun TranscriptDownloadRow(voicemail: VisualVoicemail) {
    val context = LocalContext.current
    val download by NpuModelProvisioner.state.collectAsState()
    val prefs = remember { context.getSharedPreferences("voicemail_ui", Context.MODE_PRIVATE) }
    var declined by remember { mutableStateOf(prefs.getBoolean(KEY_DOWNLOAD_DECLINED, false)) }
    var showTerms by rememberSaveable { mutableStateOf(false) }
    val ended = download.takeIf { it !is NpuModelProvisioner.State.Running }
    val chip by LiveCaptionsSupport.state.collectAsState()
    val missing by produceState<NpuModelPack?>(null, ended, chip) {
        value = withContext(Dispatchers.IO) { missingSpeechPack(context.applicationContext) }
        if (value == null) voicemail.transcripts.check()
    }
    val pack = missing ?: return
    val active = when (val now = download) {
        is NpuModelProvisioner.State.Running -> now.takeIf { it.packId == pack.id }
        is NpuModelProvisioner.State.Failed -> now.takeIf { it.packId == pack.id }
        else -> null
    }
    if (declined && active == null) {
        // "Not now" makes the offer small; it stays within reach.
        TextButton(
            onClick = {
                declined = false
                prefs.edit().putBoolean(KEY_DOWNLOAD_DECLINED, false).apply()
            },
            modifier = Modifier.testTag("vvm_download_again"),
        ) { Text(stringResource(R.string.vvm_download_title)) }
        return
    }
    Card(Modifier.fillMaxWidth().testTag("vvm_download")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.vvm_download_title), style = MaterialTheme.typography.titleMedium)
            when {
                // This pack has terms to accept: the live captions settings show them and the download.
                showTerms -> NpuCaptionSettingsSection()
                active != null -> NpuCaptionDownloadStatus(
                    state = active,
                    onCancel = { NpuModelProvisioner.cancel() },
                    onRetry = { NpuModelProvisioner.start(context, pack.id) },
                )
                else -> {
                    Text(stringResource(R.string.vvm_download_text, pack.downloadMb))
                    if (pack.language == "en") Text(stringResource(R.string.vvm_download_english))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (pack.licence.needsAcceptance) showTerms = true else NpuModelProvisioner.start(context, pack.id)
                            },
                            modifier = Modifier.testTag("vvm_download_start"),
                        ) { Text(stringResource(R.string.vvm_download_start)) }
                        TextButton(
                            onClick = {
                                declined = true
                                prefs.edit().putBoolean(KEY_DOWNLOAD_DECLINED, true).apply()
                            },
                            modifier = Modifier.testTag("vvm_download_later"),
                        ) { Text(stringResource(R.string.vvm_download_later)) }
                    }
                }
            }
        }
    }
}

private const val KEY_DOWNLOAD_DECLINED = "transcript_download_declined"

@Composable
private fun TurnOnNotice(
    voicemail: VisualVoicemail,
    mobileDataOnly: Boolean,
    chosen: Int?,
    onChoose: (Int) -> Unit,
    onShowGuide: (Int) -> Unit,
) {
    var sims by remember { mutableStateOf(voicemail.supportedSims()) }
    LifecycleResumeEffect(Unit) {
        sims = voicemail.supportedSims()
        onPauseOrDispose {}
    }
    if (sims.isEmpty()) {
        Text(stringResource(R.string.vvm_not_supported))
        return
    }
    val (selected, selectedCarrier) = sims.find { it.first == chosen } ?: sims.first()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (sims.size > 1) {
            Text(stringResource(R.string.vvm_choose_line), style = MaterialTheme.typography.labelSmall)
            sims.forEachIndexed { index, (subId, _) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = selected == subId,
                        onClick = { onChoose(subId) },
                        modifier = Modifier.testTag("vvm_sim_$index"),
                    )
                    Column {
                        Text(providerName(voicemail, subId))
                        voicemail.simDisplayName(subId)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
        Text(stringResource(R.string.vvm_notice_text, providerName(voicemail, selected)))
        if (selectedCarrier.warnBeforeActivation) {
            Text(stringResource(R.string.vvm_not_encrypted_text))
            SwitchLine(R.string.vvm_mobile_only, mobileDataOnly, voicemail::useMobileDataOnly)
        }
        Button(
            onClick = {
                voicemail.turnOn(selected)
                sims = voicemail.supportedSims()
            },
            modifier = Modifier.testTag("vvm_turn_on"),
        ) {
            Text(stringResource(R.string.vvm_turn_on))
        }
        if (remember { voicemail.samsungVoicemail() } != SamsungVoicemailState.ABSENT) {
            GuideLink { onShowGuide(selected) }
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
private fun Waiting(
    state: VoicemailState,
    samsungApp: Boolean,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onShowGuide: (Int) -> Unit,
) {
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
        if (samsungApp) {
            GuideLink { onShowGuide(state.subscriptionId) }
        }
    }
}

@Composable
private fun GuideLink(onClick: () -> Unit) {
    TextButton(onClick, Modifier.testTag("vvm_setup_guide")) { Text(stringResource(R.string.vvm_setup_guide)) }
}

@Composable
private fun UndoRow(caller: VoicemailCaller, onUndo: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.vvm_deleted))
            Text(caller.name ?: caller.number ?: stringResource(R.string.vvm_unknown_caller), style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = onUndo, modifier = Modifier.testTag("vvm_undo")) {
            Text(stringResource(R.string.vvm_undo))
        }
    }
}

/** When, how long and whether it was heard, as in "9:42 AM, 0:31, New". */
@Composable
internal fun messageFacts(message: SavedVoicemail): String {
    val time = DateUtils.getRelativeTimeSpanString(message.receivedAtMs)
    val length = clock(message.durationSeconds * 1000)
    return "$time · $length · " + stringResource(if (message.heard) R.string.vvm_heard else R.string.vvm_new)
}

/** The whole card opens the message. Of its text it shows one line. */
@Composable
private fun MessageCard(message: SavedVoicemail, caller: VoicemailCaller, transcript: VoicemailTranscript?, onOpen: () -> Unit) {
    Card(onOpen, Modifier.fillMaxWidth().testTag("vvm_message")) {
        Column(Modifier.padding(12.dp)) {
            Text(
                caller.name ?: caller.number ?: stringResource(R.string.vvm_unknown_caller),
                fontWeight = if (message.heard) FontWeight.Normal else FontWeight.Bold,
            )
            if (caller.name != null && caller.number != null) Text(caller.number, style = MaterialTheme.typography.bodySmall)
            Text(messageFacts(message), style = MaterialTheme.typography.bodySmall)
            when (transcript?.status) {
                TranscriptStatus.MAKING -> Text(stringResource(R.string.vvm_transcript_making))
                TranscriptStatus.WAITING -> Text(stringResource(R.string.vvm_transcript_waiting))
                TranscriptStatus.TEXT ->
                    Text(transcript.text, Modifier.testTag("vvm_preview"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TranscriptStatus.NO_SPEECH -> Text(stringResource(R.string.vvm_transcript_none))
                TranscriptStatus.FAILED, null -> Unit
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
            modifier = Modifier.testTag("vvm_mobile_only"),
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

/** At most this many rows stand above the first message. */
private const val HEADER_ROWS = 6
