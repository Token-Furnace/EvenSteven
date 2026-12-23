package org.evensteven.phone.ui.messages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.core.content.ContextCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.evensteven.phone.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.messaging.ProviderMessageService
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.service.SipCallGuards
import org.evensteven.phone.sms.carrierFailureText
import org.evensteven.phone.sms.CarrierSmsHistoryHolder
import org.evensteven.phone.sms.SmsRoleSupportHolder
import org.evensteven.smsprovider.SmsSubscriptionEligibility
import org.evensteven.smsprovider.SmsSubscriptionCandidate
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.BoundSimLine
import org.evensteven.phone.ui.components.LinePickerDialog
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.LineTransportKind

/**
 * Persisted composer + SIM-loss block state per thread (Refs #41 persistence
 * leg): the draft text and the user's last explicit line choice. Block flags
 * are deliberately NOT stored — after a restart the block is re-derived from
 * the persisted choice plus the current subscription state.
 */
interface ComposerSimLossStore {
    fun draft(threadKey: String): String
    fun saveDraft(threadKey: String, draft: String)
    fun chosenLineId(threadKey: String): String?
    fun saveChosenLineId(threadKey: String, lineId: String?)
    fun clear(threadKey: String)

    /** New-message dialog draft record (target/body/last line choice), fixed key. */
    fun dialogRecord(): DialogDraftRecord?
    fun saveDialogRecord(record: DialogDraftRecord?)
}

/** Draft fields of the new-message dialog that must survive a process restart. */
data class DialogDraftRecord(
    val target: String = "",
    val body: String = "",
    val chosenLineId: String? = null,
)

/** SharedPreferences-backed [ComposerSimLossStore] (settings-repository pattern). */
class PrefsComposerSimLossStore(context: android.content.Context) : ComposerSimLossStore {
    private val prefs = context.applicationContext.getSharedPreferences(
        "evensteven_composer_simloss", android.content.Context.MODE_PRIVATE
    )

    override fun draft(threadKey: String): String = prefs.getString(draftKey(threadKey), null) ?: ""

    override fun saveDraft(threadKey: String, draft: String) {
        prefs.edit().let { edit ->
            if (draft.isEmpty()) edit.remove(draftKey(threadKey)) else edit.putString(draftKey(threadKey), draft)
            edit.apply()
        }
    }

    override fun chosenLineId(threadKey: String): String? =
        prefs.getString(lineKey(threadKey), null)?.ifEmpty { null }

    override fun saveChosenLineId(threadKey: String, lineId: String?) {
        prefs.edit().let { edit ->
            if (lineId.isNullOrEmpty()) edit.remove(lineKey(threadKey)) else edit.putString(lineKey(threadKey), lineId)
            edit.apply()
        }
    }

    override fun clear(threadKey: String) {
        prefs.edit().remove(draftKey(threadKey)).remove(lineKey(threadKey)).apply()
    }

    override fun dialogRecord(): DialogDraftRecord? =
        prefs.getString(DIALOG_KEY, null)?.let(::decodeDialogDraftRecord)

    override fun saveDialogRecord(record: DialogDraftRecord?) {
        prefs.edit().let { edit ->
            if (record == null) edit.remove(DIALOG_KEY)
            else edit.putString(DIALOG_KEY, encodeDialogDraftRecord(record))
            edit.apply()
        }
    }

    private fun draftKey(threadKey: String) = "draft:$threadKey"
    private fun lineKey(threadKey: String) = "line:$threadKey"

    private companion object {
        private const val DIALOG_KEY = "new_message_dialog"
    }
}

/** In-memory [ComposerSimLossStore] fakes use; also the process-restart simulation seam. */
class MemoryComposerSimLossStore : ComposerSimLossStore {
    private val drafts = mutableMapOf<String, String>()
    private val lines = mutableMapOf<String, String?>()
    private var dialog: DialogDraftRecord? = null

    override fun draft(threadKey: String): String = drafts[threadKey] ?: ""
    override fun saveDraft(threadKey: String, draft: String) {
        if (draft.isEmpty()) drafts.remove(threadKey) else drafts[threadKey] = draft
    }
    override fun chosenLineId(threadKey: String): String? = lines[threadKey] ?: null
    override fun saveChosenLineId(threadKey: String, lineId: String?) {
        if (lineId.isNullOrEmpty()) lines.remove(threadKey) else lines[threadKey] = lineId
    }
    override fun clear(threadKey: String) {
        drafts.remove(threadKey)
        lines.remove(threadKey)
    }
    override fun dialogRecord(): DialogDraftRecord? = dialog
    override fun saveDialogRecord(record: DialogDraftRecord?) {
        dialog = record?.takeIf { it != DialogDraftRecord() }
    }
}

/** Stable encoding of [DialogDraftRecord] for one prefs string (unit-separator joined, escaped). */
fun encodeDialogDraftRecord(record: DialogDraftRecord): String {
    fun esc(s: String) = s.replace("\u001e", "\u001e0").replace("\u001f", "\u001e1")
    return listOf(esc(record.target), esc(record.body), esc(record.chosenLineId ?: "")).joinToString("\u001f")
}

/** Inverse of [encodeDialogDraftRecord]; null on a wrong shape, never throws. */
fun decodeDialogDraftRecord(saved: String?): DialogDraftRecord? {
    if (saved == null) return null
    val parts = saved.split("\u001f")
    if (parts.size != 3) return null
    fun unesc(s: String) = s.replace("\u001e1", "\u001f").replace("\u001e0", "\u001e")
    val line = unesc(parts[2]).ifEmpty { null }
    return DialogDraftRecord(target = unesc(parts[0]), body = unesc(parts[1]), chosenLineId = line)
}

/**
 * Wiring layer for the Messages tab.
 *
 * This file retains the three public entry signatures used by MainActivity and
 * owns every repo/SDK/Android-platform dependency: it maps model objects to the
 * pure UI models (MessagesMapping), holds reducer-driven Compose state, resolves
 * string resources, and delegates all rendering to the sibling components
 * (MessagesThreadList / MessagesConversation / MessagesComposer /
 * MessagesNewMessageDialog), which take only pure UI models and callbacks.
 */

// ---------------------------------------------------------------------------
// Saveable thread-sheet state (Refs #41 persistence leg)
// ---------------------------------------------------------------------------

/**
 * Saveable encoding of [ThreadUiState]: the four Bundle-safe text fields, four
 * fixed slots. [isOnline] is deliberately excluded — availability is
 * re-derived from the account on every render and corrected by the existing
 * IsOnlineChanged effect, so a stale saved value can never pin an offline
 * thread online (or the reverse).
 */
fun ThreadUiState.encodeThreadSaveable(): List<String> = listOf(
    draft,
    sendError ?: "",
    actionMessageId ?: "",
    actionMessageKey ?: "",
)

/** Inverse of [ThreadUiState.encodeThreadSaveable]; null on a wrong shape, never throws. */
fun decodeThreadUiStateSaveable(saved: List<String>?): ThreadUiState? {
    if (saved == null || saved.size != 4) return null
    return ThreadUiState(
        draft = saved[0],
        sendError = saved[1].ifEmpty { null },
        actionMessageId = saved[2].ifEmpty { null },
        actionMessageKey = saved[3].ifEmpty { null },
    )
}

/**
 * Saveable encoding of [NewMessageUiState]: the four text fields, the
 * registration kind by stable name, and whether the draft was started (a
 * started draft keeps its sender, #820). A running send is not in here: the
 * dialog's send token says whether one is still open. [selectedRegistration] is re-derived by the
 * wiring on every render, so an unknown renamed enum falls back to UNREGISTERED
 * instead of throwing (precedent: the persisted settings enum pattern).
 */
fun NewMessageUiState.encodeNewMessageUiSaveable(): List<String> = listOf(
    selectedAccountId,
    target,
    body,
    errorText ?: "",
    selectedRegistration.name,
    draftStarted.toString(),
)

/** Inverse of [NewMessageUiState.encodeNewMessageUiSaveable]; null on a wrong shape, never throws. */
fun decodeNewMessageUiSaveable(saved: List<String>?): NewMessageUiState? {
    if (saved == null || saved.size != 6) return null
    val registration = RegistrationKind.entries.firstOrNull { it.name == saved[4] }
        ?: RegistrationKind.UNREGISTERED
    return NewMessageUiState(
        selectedAccountId = saved[0],
        target = saved[1],
        body = saved[2],
        errorText = saved[3].ifEmpty { null },
        selectedRegistration = registration,
        // Unreadable: keep the sender rather than let it move.
        draftStarted = saved[5].toBooleanStrictOrNull() ?: true,
    )
}

/**
 * State a new-message dialog opens with: [fresh], or the stored draft. That
 * draft was started by the user, so it stays on its own line (#820, Refs #41).
 */
fun seedNewMessageUiState(fresh: NewMessageUiState, record: DialogDraftRecord?): NewMessageUiState =
    if (record == null || record == DialogDraftRecord()) {
        fresh
    } else {
        fresh.copy(
            target = fresh.target.ifBlank { record.target },
            body = record.body,
            selectedAccountId = record.chosenLineId ?: fresh.selectedAccountId,
            draftStarted = true,
        )
    }

/** What to store of this dialog: only a started draft, and not one that is being sent. */
fun NewMessageUiState.draftRecordOrNull(): DialogDraftRecord? =
    if (draftStarted && !sending) {
        DialogDraftRecord(target = target, body = body, chosenLineId = selectedAccountId.ifEmpty { null })
    } else {
        null
    }

/**
 * Live active subscription ids, fail-closed empty (Refs #41). Mirrors the proof
 * flavor's candidatesNow() subscription evidence without referencing smsRoleProof
 * sources: a disabled/removed SIM must never pass as eligible.
 */
private fun activeSubscriptionIds(context: Context): Set<Int> {
    // Explicit permission gate (lint MissingPermission): without
    // READ_PHONE_STATE the answer is fail-closed empty, same as the
    // runCatching fallback below.
    if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_PHONE_STATE) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return emptySet()
    }
    return runCatching {
        android.telephony.SubscriptionManager.from(context)?.activeSubscriptionInfoList
            ?.map { it.subscriptionId }?.toSet()
    }.getOrNull().orEmpty()
}

/**
 * Eligibility candidates exactly like the carrier send stack builds them:
 * bindings with subscriptionId >= 0, smsCapable = enabled = live active subscription.
 */
private fun simCandidates(simInventory: SimInventory, context: Context): List<SmsSubscriptionCandidate> {
    val active = activeSubscriptionIds(context.applicationContext)
    return simInventory.bindings.mapNotNull { binding: BoundSimLine<*> ->
        binding.subscriptionId?.takeIf { it >= 0 }?.let { subId ->
            SmsSubscriptionCandidate(
                subId, binding.descriptor.slotIndex,
                smsCapable = subId in active, enabled = subId in active,
            )
        }
    }.distinctBy { it.subscriptionId }
}

/** Pre-send SIM-loss gate verdict for [chosenSubId] (Refs #41). */
private fun simLossGateFor(chosenSubId: Int, context: Context, simInventory: SimInventory): SimLossGate {
    val label = simInventory.bindings.firstOrNull { it.subscriptionId == chosenSubId }
        ?.descriptor?.effectiveLabel
    val roleReadyNow = SmsRoleSupportHolder.actionFor(context) == org.evensteven.phone.ui.sms.SmsRoleAction.ALREADY_HELD
    val decision = SmsSubscriptionEligibility.decide(simCandidates(simInventory, context), chosenSubId, roleReadyNow)
    return simLossBlock(decision, chosenSubId, label)
}

/** Plain-words reason for a sim-loss block, naming the chosen line (Refs #41). Texts have their own wording (#864). */
internal fun Blocked.plain(context: Context): String {
    val label = lineLabel ?: context.getString(R.string.sim_badge)
    return when (reasonKind) {
        // The same words as when the send itself finds the role missing.
        is SimLossReasonKind.NotReady -> carrierFailureText(
            VoipMessageSendResult.Failed("sms_role_not_held"),
            context.getString(R.string.msg_status_failed),
            context.getString(R.string.msg_status_not_confirmed),
        )
        SimLossReasonKind.AmbiguousRequiresChoice -> context.getString(R.string.choose_line)
        else -> context.getString(R.string.messages_sim_unavailable, label)
    }
}

@Composable
fun MessagesTab(
    conversations: List<VoipConversation>,
    listState: LazyListState,
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>,
    onOpenConversation: (VoipConversation) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onComposeNew: () -> Unit
) {
    val carrierLabel = stringResource(org.evensteven.phone.R.string.sim_badge)
    val items = remember(conversations, sipAccounts, sipStatuses, carrierLabel) {
        conversations.toThreadListItems(sipAccounts, sipStatuses, carrierLabel)
    }
    val hasEnabledSip = remember(sipAccounts) { hasEnabledSipAccount(sipAccounts) }

    ThreadList(
        items = items,
        listState = listState,
        hasEnabledSip = hasEnabledSip,
        onOpen = { index, _ ->
            conversations.getOrNull(index)?.let(onOpenConversation)
        },
        onDeleteConversation = onDeleteConversation,
        onComposeNew = onComposeNew
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageThreadSheet(
    conversation: VoipConversation,
    messages: List<VoipMessage>,
    account: SipAccount?,
    accountStatus: AccountStatus?,
    simInventory: SimInventory,
    /** The outcome may come later; `onResult` answers false when this thread is no longer shown. */
    onSend: (
        accountId: String, target: String, body: String, displayName: String,
        onResult: (VoipMessageSendResult) -> Boolean,
    ) -> Unit,
    onCallPeer: (accountId: String, target: String, displayName: String) -> Unit,
    onDeleteMessage: (messageId: String) -> Unit,
    onDeleteThread: () -> Unit,
    onActiveThreadChanged: (String?) -> Unit,
    onDismiss: () -> Unit,
    /** A text sent from another line is in that line's thread: show it there. */
    onSentInOtherThread: (threadKey: String) -> Unit = {},
    store: ComposerSimLossStore = PrefsComposerSimLossStore(LocalContext.current)
) {
    val context = LocalContext.current
    val app = org.evensteven.phone.EvenStevenApp.instance
    val pictureRevision by app.providerMessages.pictureRevision.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    val issues = remember(context) { org.evensteven.phone.ui.components.loadProviderIssues(context) }
    val tokenIssueRow = org.evensteven.phone.ui.components.providerIssueById(issues, "provider.voipms.token-route-switch-off")

    // Carrier thread: no SIP registration; role + subscription are checked at send.
    val isCarrier = conversation.transport == org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS
    // Blocked folder rows are provider-owned close-only (no delete/picture
    // path in the blocked store); don't offer those affordances (#448).
    val blockedKey = org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY
    val isBlockedThread = conversation.threadKey == blockedKey || conversation.accountId == blockedKey
    val online = isCarrier || isOnline(account, accountStatus)
    var threadState by rememberSaveable(
        conversation.threadKey,
        stateSaver = Saver(
            save = { it.encodeThreadSaveable() },
            restore = { saved ->
                decodeThreadUiStateSaveable(saved) ?: ThreadUiState(
                    draft = store.draft(conversation.threadKey),
                    isOnline = false
                )
            }
        )
    ) {
        mutableStateOf(ThreadUiState(draft = store.draft(conversation.threadKey), isOnline = online))
    }
    LaunchedEffect(online) {
        threadState = reduceThreadUiState(threadState, ThreadUiEvent.IsOnlineChanged(online))
    }
    // Persist the draft write-through (Refs #41 persistence leg): every change,
    // including programmatic clears on send success, lands in the store so a
    // process restart reopens the thread with the draft intact.
    LaunchedEffect(threadState.draft) {
        store.saveDraft(conversation.threadKey, threadState.draft)
    }
    // Render with the freshly computed availability (same value the effect stores).
    val effectiveState = threadState.copy(
        isOnline = online,
        peer = conversation.remoteAddress,
        line = if (isCarrier) null else app.providerMessages.lineOf(conversation.accountId)
    )

    // --- Sim-loss pre-send gate (issue #41) ---
    // For carrier threads, gate the chosen line before any send attempt.
    // Candidates exactly like SmsRoleEntries.candidatesNow(): bindings from simInventory
    // with subscriptionId>=0, smsCapable=enabled= subId in activeSubscriptionInfoList ids.
    val simLossGate by remember(conversation, simInventory, effectiveState.draft) {
        mutableStateOf<SimLossGate?>(null)
    }

    // Helper to compute the gate synchronously when needed (declared before the
    // latch so restore/seed can re-derive; takes the override explicitly and
    // never reads the latch, so re-derivation cannot see half-restored state).
    fun computeSimLossGateFor(overrideLineId: String?): SimLossGate? {
        if (!isCarrier || isBlockedThread) return null
        val baseSubId = conversation.accountId.removePrefix("carrier:").toIntOrNull() ?: return null
        // A line chosen through the recovery picker overrides the thread's bound SIM
        // for the next send; the pre-send gate still requires it to be eligible.
        val overrideSubId = overrideLineId?.removePrefix("carrier:")?.toIntOrNull()
        val chosen = if (overrideLineId != null && overrideSubId == null) {
            // Unparseable override: fail closed with a stale-selection block
            // instead of silently falling back to the thread's bound SIM.
            return Blocked(SimLossReasonKind.SelectionStale, selectedSubscriptionId = null, lineLabel = null)
        } else overrideSubId ?: baseSubId
        return simLossGateFor(chosen, context, simInventory)
    }
    var simLossLatch by rememberSaveable(
        conversation.threadKey,
        stateSaver = Saver(
            save = { it.encodeSaveable() },
            restore = {
                // Re-derive on every restore (rotation or restart alike): block
                // flags are never restored stale — only the user's last explicit
                // line choice survives, persisted write-through in the store,
                // and the block is recomputed from it plus the current
                // subscription state (Refs #41 persistence leg).
                val lineId = store.chosenLineId(conversation.threadKey)
                simLossLatchRestored(lineId, computeSimLossGateFor(lineId))
            }
        )
    ) {
        mutableStateOf(
            simLossLatchRestored(
                store.chosenLineId(conversation.threadKey),
                computeSimLossGateFor(store.chosenLineId(conversation.threadKey)),
            )
        )
    }
    // Persist the user's last explicit line choice write-through (Refs #41
    // persistence leg): the recovery-picker choice survives rotation/restart,
    // and a successful send (which clears it) removes it from the store.
    LaunchedEffect(simLossLatch.chosenLineId) {
        store.saveChosenLineId(conversation.threadKey, simLossLatch.chosenLineId)
    }

    fun computeSimLossGate(): SimLossGate? = computeSimLossGateFor(simLossLatch.chosenLineId)

    // Blocked: plain reason, the text stays, nothing is sent.
    fun blockSend(block: Blocked) {
        simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnBlocked(block))
        threadState = reduceThreadUiState(threadState, ThreadUiEvent.SendFailed(block.plain(context)))
    }

    // The line the next text leaves from: the user's explicit choice, else the thread's own SIM.
    fun sendAccountId(): String = simLossLatch.chosenLineId ?: conversation.accountId

    val shown = remember(conversation.threadKey) { java.util.concurrent.atomic.AtomicBoolean(true) }

    // The composer is free again while a text is on its way, so its outcome may
    // find a newer draft. A line choice ends with a sent text only when no draft
    // still relies on it, and it comes back with a text that returns (Refs #41).
    fun settleLineChoice(sentFrom: String, res: VoipMessageSendResult) {
        val choiceDone = res is VoipMessageSendResult.Dispatched && threadState.draft.isBlank()
        simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnSendDispatched(choiceDone))
        if (res is VoipMessageSendResult.Failed && simLossLatch.chosenLineId == null &&
            sentFrom != conversation.accountId
        ) {
            simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnLineChosen(sentFrom))
        }
        if (choiceDone && shown.get() && sentFrom != conversation.accountId) {
            (res as? VoipMessageSendResult.Dispatched)?.threadKey?.takeIf { it.isNotBlank() }?.let(onSentInOtherThread)
        }
    }
    var showLinePicker by rememberSaveable { mutableStateOf(false) }

    // A blocked composer always says why: the reason comes from the gate itself, not
    // from the latch, which a new choice of an equally blocked line has just cleared.
    // "Not confirmed" of an earlier text outranks it (Refs #41).
    val notConfirmed = stringResource(R.string.msg_status_not_confirmed)

    val messageItems = remember(messages) { messages.toMessageItems() }

    DisposableEffect(conversation.threadKey) {
        onActiveThreadChanged(conversation.threadKey)
        onDispose {
            shown.set(false)
            onActiveThreadChanged(null)
        }
    }

    LaunchedEffect(messageItems.size) {
        if (messageItems.isNotEmpty()) {
            listState.animateScrollToItem(messageItems.lastIndex)
            kotlinx.coroutines.delay(500) // pictures load after the first layout
            listState.scrollToItem(messageItems.lastIndex, Int.MAX_VALUE / 2)
        }
    }

    val regState = accountStatus?.state ?: RegistrationState.UNREGISTERED
    val offlineBanner = stringResource(
        R.string.msg_account_offline,
        account?.effectiveLabel ?: "SIP",
        SipCallGuards.rawAccountState(regState, accountStatus?.detail)
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp)
        ) {
            if (conversation.threadKey.startsWith("mms:")) {
                // Registry MMS threads render their cards through the host:
                // no conversation rows, composer or picture buttons.
                MmsCardHost(threadKey = conversation.threadKey)
            } else {
            ThreadConversation(
                title = conversation.remoteDisplayName,
                headerSubtitle = threadHeaderSubtitle(
                    accountLabel = if (isCarrier) stringResource(R.string.sim_badge) else account?.effectiveLabel,
                    remoteAddress = conversation.remoteAddress
                ),
                registrationKind = regState.toRegistrationKind(),
                bannerText = if (online) null else offlineBanner,
                canCall = effectiveState.canCall && !isCarrier,
                items = messageItems,
                listState = listState,
                isOnline = online,
                onCall = {
                    onCallPeer(conversation.accountId, conversation.remoteAddress, conversation.remoteDisplayName)
                },
                onDeleteThread = onDeleteThread,
                canDeleteThread = !isBlockedThread,
                onLongPressMessage = { item ->
                    threadState = reduceThreadUiState(
                        threadState,
                        ThreadUiEvent.MessageLongPressed(messageId = item.id, stableKey = item.stableKey)
                    )
                },
                onTapMessage = { item ->
                    if (item.id.startsWith("mms:") && item.id.endsWith(":pending")) {
                        Thread {
                            org.evensteven.phone.sms.CarrierSmsHistoryHolder.retryPictureDownload(context, item.id)
                        }.start()
                    } else if (app.providerMessages.pictures(item.id).any { !it.isReady }) {
                        app.providerMessages.retryPictures(item.id)
                    }
                },
                picturesOf = { item -> remember(pictureRevision, item.id) { app.providerMessages.pictures(item.id) } },
                providerName = account?.preset?.brandName ?: "the provider",
                providerIssueRow = tokenIssueRow,
                onCopyProviderWords = { words ->
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("SIP Message", words))
                    Toast.makeText(context, context.getString(R.string.messages_copied), Toast.LENGTH_SHORT).show()
                },
                onRetryMessage = retry@{ item ->
                    if (ProviderMessageService.isOutgoing(item.id)) {
                        app.providerMessages.retry(item.id)
                        return@retry
                    }
                    if (isCarrier && item.id.startsWith("mms:")) {
                        Thread {
                            if (!org.evensteven.phone.sms.CarrierSmsHistoryHolder.retryPictureSend(context, item.id)) {
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    val notSent = context.getString(R.string.messages_mms_picture_not_sent)
                                    Toast.makeText(context, notSent, Toast.LENGTH_SHORT).show()
                                    EvenStevenEvents.text(kind = "toast", text = notSent)
                                }
                            }
                        }.start()
                        return@retry
                    }
                    // Before the failed row is taken: a blocked retry must leave it there (Refs #41).
                    val gate = computeSimLossGate()
                    if (gate is Blocked) {
                        blockSend(gate)
                        return@retry
                    }
                    if (isCarrier) {
                        // The new attempt replaces the failed bubble.
                        if (!org.evensteven.phone.sms.CarrierSmsHistoryHolder.takeFailed(context, item.id)) return@retry
                    } else {
                        onDeleteMessage(item.id)
                    }
                    // An earlier "not sent" must not outlive this attempt; the draft stays.
                    threadState = reduceThreadUiState(threadState, ThreadUiEvent.SendSucceeded(clearDraftOnSuccess = false))
                    val sentFrom = sendAccountId()
                    onSend(
                        sentFrom,
                        conversation.remoteAddress,
                        item.body,
                        conversation.remoteDisplayName
                    ) { res ->
                        threadState = reduceThreadUiState(
                            threadState,
                            // The failed row is gone: without a new row the text must come back.
                            ThreadUiEvent.SendSettled(item.body, res.seenFromThread(sentFrom, conversation.accountId).toSendOutcome())
                        )
                        settleLineChoice(sentFrom, res)
                        shown.get()
                    }
                }
            )

            if (conversation.transport == org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS &&
                !isBlockedThread
            ) {
                val pick = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
                ) { picked ->
                    if (picked != null) {
                        // Check sim-loss gate before sending picture (Refs #41)
                        val gate = computeSimLossGate()
                        when (gate) {
                            is Sendable -> {
                                val words = effectiveState.draftForSendOrNull().orEmpty()
                                val sub = sendAccountId().removePrefix("carrier:").toIntOrNull() ?: -1
                                Thread {
                                    val sent = org.evensteven.phone.sms.CarrierSmsHistoryHolder.sendPicture(
                                        context, sub, conversation.remoteAddress, picked, words,
                                    )
                                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(false))
                                        if (sent) {
                                            threadState = reduceThreadUiState(threadState, ThreadUiEvent.DraftChanged(""))
                                        } else {
                                            val notSent = context.getString(R.string.messages_mms_picture_not_sent)
                                            Toast.makeText(context, notSent, Toast.LENGTH_SHORT).show()
                                            EvenStevenEvents.text(kind = "toast", text = notSent)
                                        }
                                    }
                                }.start()
                            }
                            is Blocked -> {
                                threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(false))
                                blockSend(gate)
                            }
                            null -> {
                                threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(false))
                            }
                        }
                    } else {
                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(false))
                    }
                }
                androidx.compose.material3.TextButton(
                    onClick = {
                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(true))
                        pick.launch(
                            androidx.activity.result.PickVisualMediaRequest(
                                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    },
                    modifier = Modifier.testTag("messages_add_picture"),
                ) { androidx.compose.material3.Text(stringResource(R.string.messages_mms_add_picture)) }
            }

            if (conversation.transport != org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS &&
                app.providerMessages.isReady(conversation.accountId)
            ) {
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                val warnEngine = androidx.compose.runtime.remember(context, conversation.accountId) {
                    org.evensteven.phone.messaging.attachwarn.AttachWarnEngine(context) { id ->
                        when {
                            app.sipAccountRepository.getVoipMsTokens().containsKey(id) -> "token"
                            app.sipAccountRepository.getMessageRelays().containsKey(id) -> "relay"
                            else -> null
                        }
                    }
                }
                var warnDialog by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<org.evensteven.phone.messaging.attachwarn.AttachWarnDialogState?>(null) }
                var pendingSend by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<(() -> Unit)?>(null) }
                var dontWarn by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                var supportIssue by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<org.evensteven.phone.ui.components.ProviderIssue?>(null) }
                val pick = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
                ) { picked ->
                    if (picked != null) {
                        val words = effectiveState.draftForSendOrNull().orEmpty()
                        val accountId = conversation.accountId
                        val remote = conversation.remoteAddress
                        val displayName = conversation.remoteDisplayName
                        val doSend: () -> Unit = {
                            scope.launch {
                                val picture = withContext(Dispatchers.IO) { readPictureForSending(context, picked) }
                                val res = app.callCoordinator.sendPictures(
                                    accountId, remote, words,
                                    displayName, listOfNotNull(picture),
                                )
                                threadState = reduceThreadUiState(
                                    threadState,
                                    ThreadUiEvent.SendOutcomeReceived(outcome = res.toSendOutcome(), clearDraftOnSuccess = true),
                                )
                                threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(false))
                            }
                        }
                        scope.launch {
                            val lineAccount = account ?: app.sipAccountRepository.getAccount(accountId)
                            val state = withContext(Dispatchers.IO) {
                                // Spec L71: check the resize ladder's OUTPUT (type/size
                                // after any conversion the app does before sending).
                                val converted = readPictureForSending(context, picked)
                                warnEngine.check(lineAccount, accountId, picked, java.time.LocalDate.now().toString(), converted)
                            }
                            if (state == null) {
                                doSend()
                            } else {
                                pendingSend = doSend
                                warnDialog = state.copy(otherNumber = remote)
                            }
                        }
                    } else {
                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(false))
                    }
                }
                androidx.compose.material3.TextButton(
                    onClick = {
                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(true))
                        pick.launch(
                            androidx.activity.result.PickVisualMediaRequest(
                                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    },
                    modifier = Modifier.testTag("line_messages_add_picture"),
                ) { androidx.compose.material3.Text(stringResource(R.string.messages_mms_add_picture)) }
                warnDialog?.let { state ->
                    if (state.row.tier == org.evensteven.phone.messaging.attachwarn.AttachTier.FAILS) {
                        org.evensteven.phone.messaging.attachwarn.AttachWarnFailsDialog(
                            state = state,
                            onCopySupport = { message ->
                                supportIssue = org.evensteven.phone.messaging.attachwarn.attachWarnIssue(state, message)
                            },
                            onSeeResults = {
                                val url = state.table.resultsUrl(state.providerId, state.row.resultsPageAnchor)
                                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                runCatching { context.startActivity(intent) }
                            },
                            onSendAnyway = { warnDialog = null; pendingSend?.invoke(); pendingSend = null },
                            onCancel = { warnDialog = null; pendingSend = null; dontWarn = false },
                        )
                    } else {
                        org.evensteven.phone.messaging.attachwarn.AttachWarnUnreliableDialog(
                            state = state,
                            onSeeResults = {
                                val url = state.table.resultsUrl(state.providerId, state.row.resultsPageAnchor)
                                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                runCatching { context.startActivity(intent) }
                            },
                            onCopySupport = { message ->
                                supportIssue = org.evensteven.phone.messaging.attachwarn.attachWarnIssue(state, message)
                            },
                            onSendAnyway = {
                                if (dontWarn && state.row.optOutSupported) {
                                    org.evensteven.phone.messaging.attachwarn.AttachWarnOptOut(context).setOptOut(
                                        state.providerId, state.canonical,
                                        org.evensteven.phone.messaging.attachwarn.attachwarnRowStamp(state.row), true
                                    )
                                }
                                warnDialog = null
                                pendingSend?.invoke()
                                pendingSend = null
                                dontWarn = false
                            },
                            onCancel = { warnDialog = null; pendingSend = null; dontWarn = false },
                            onDontWarnChanged = { dontWarn = it },
                            dontWarn = dontWarn,
                        )
                    }
                }
                supportIssue?.let { issue ->
                    org.evensteven.phone.ui.components.ProviderIssueSheet(
                        issue = issue,
                        fill = org.evensteven.phone.ui.components.ProviderIssueFill(),
                        onDismiss = { supportIssue = null }
                    )
                }
            }

            // Compute gate for this render (Refs #41)
            val gate = computeSimLossGate()
            val isSimLossBlocked = gate is Blocked

            // Update latch when gate changes to blocked
            LaunchedEffect(gate) {
                if (gate is Blocked) {
                    val block = gate as Blocked
                    simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnBlocked(block))
                }
            }

            // Effective state for composer: if sim-loss blocked, treat as offline for send gating
            val composerState = if (gate is Blocked) {
                effectiveState.copy(
                    isOnline = false,
                    sendError = simLossSendError(threadState.sendError, notConfirmed, gate.plain(context), threadState.draft)
                )
            } else {
                effectiveState
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
            ) {
                MessageComposer(
                    state = composerState,
                    onDraftChanged = { text ->
                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.DraftChanged(text))
                        if (isSimLossBlocked) {
                            simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnDraftChanged)
                        }
                    },
                    onSend = {
                        val text = composerState.draftForSendOrNull()
                        if (text != null) {
                            // Re-check gate at send time (Refs #41)
                            val sendGate = computeSimLossGate()
                            if (sendGate is Blocked) {
                                blockSend(sendGate)
                            } else {
                                val sentFrom = sendAccountId()
                                threadState = reduceThreadUiState(threadState, ThreadUiEvent.SendStarted)
                                onSend(
                                    sentFrom,
                                    conversation.remoteAddress,
                                    text,
                                    conversation.remoteDisplayName
                                ) { res ->
                                    threadState = reduceThreadUiState(
                                        threadState,
                                        ThreadUiEvent.SendSettled(text, res.seenFromThread(sentFrom, conversation.accountId).toSendOutcome())
                                    )
                                    settleLineChoice(sentFrom, res)
                                    shown.get()
                                }
                            }
                        }
                    }
                )

                // "Choose line" button when carrier+blocked (Refs #41)
                if (isSimLossBlocked) {
                    androidx.compose.material3.TextButton(
                        onClick = { showLinePicker = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("messages_choose_line"),
                    ) {
                        Text(
                            text = stringResource(R.string.choose_line),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
            }
        }
    }

    // Line picker for sim-loss recovery (Refs #41)
    if (showLinePicker) {
        val availableLines = remember(simInventory) {
            AvailableLinesSnapshot(
                sims = simInventory.bindings.map { it.descriptor },
                sips = emptyList()
            )
        }
        LinePickerDialog(
            targetDisplay = conversation.remoteDisplayName,
            lines = availableLines,
            filterKind = LineTransportKind.SIM,
            onSelectLine = { chosenLine ->
                showLinePicker = false
                when (chosenLine) {
                    is CallLineId.Sim -> {
                        // Find the subscriptionId for this SIM
                        val subId = simInventory.bindings
                            .firstOrNull { it.descriptor.id == chosenLine }?.subscriptionId?.takeIf { it >= 0 }
                        subId?.let { newSubId ->
                            // Update the conversation's accountId to the new choice
                            // The pre-send gate will re-check on next Send tap
                            simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnLineChosen("carrier:$newSubId"))
                        }
                    }
                    else -> Unit // SIP not shown due to filterKind = SIM
                }
            },
            onDismiss = { showLinePicker = false }
        )
    }

    resolveActionMessage(messageItems, threadState)?.let { selected ->
        MessageActionDialog(
            item = selected,
            showDelete = !isBlockedThread,
            onCopy = { item ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("SIP Message", item.body))
                val copied = context.getString(R.string.messages_copied)
                Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                EvenStevenEvents.text(kind = "toast", text = copied)
                threadState = reduceThreadUiState(threadState, ThreadUiEvent.ActionDismissed)
            },
            onDelete = { item ->
                onDeleteMessage(item.id)
                threadState = reduceThreadUiState(threadState, ThreadUiEvent.ActionDismissed)
            },
            onDismiss = {
                threadState = reduceThreadUiState(threadState, ThreadUiEvent.ActionDismissed)
            }
        )
    }
}

@Composable
fun NewSipMessageDialog(
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>,
    simInventory: SimInventory,
    initialTarget: String = "",
    carrierOptions: List<AccountOptionUi> = emptyList(),
    lastUsedSenderId: String? = null,
    onSenderUsed: (senderId: String) -> Unit = {},
    /** The outcome may come later; `onResult` answers false when this dialog is no longer shown. */
    onSend: (accountId: String, target: String, body: String, onResult: (VoipMessageSendResult) -> Boolean) -> Unit,
    onOpenThread: (accountId: String, target: String, threadKey: String) -> Unit,
    onDismiss: () -> Unit,
    store: ComposerSimLossStore = PrefsComposerSimLossStore(LocalContext.current)
) {
    val dialogContext = LocalContext.current

    // Carrier (SIM) options have no SIP registration: the role gate at send
    // time is authoritative, so they present as REGISTERED for canSend.
    // Only SIMs that are there now: a gone SIM must not remain sendable (Refs #41).
    val senderOptions = remember(sipAccounts, sipStatuses, carrierOptions, simInventory) {
        val availableSims = simInventory.bindings
            .mapNotNull { binding -> binding.subscriptionId?.takeIf { it >= 0 }?.let { "carrier:$it" } }
            .toSet()
        sipAccounts.toEnabledAccountOptions(sipStatuses) +
            carrierOptions.filter { !it.id.startsWith("carrier:") || it.id in availableSims }
    }
    val senderId = composerSenderId(
        lastUsedId = lastUsedSenderId,
        options = senderOptions,
        defaultId = defaultAccountId(sipAccounts, sipStatuses)
    )

    // A send on its way survives too: this screen may be recreated before its outcome.
    var sendToken by rememberSaveable { mutableStateOf<String?>(null) }
    val notConfirmed = stringResource(R.string.msg_status_not_confirmed)

    // An untouched dialog opens with the last-used sender (#820). A stored draft
    // keeps the line it was started on, also when that SIM is gone now: it is
    // then blocked until the user chooses another line (Refs #41).
    fun seedDialogUiState(): NewMessageUiState = seedNewMessageUiState(
        fresh = withComposerSender(initialNewMessageUiState(sipAccounts, sipStatuses, initialTarget), senderId),
        record = store.dialogRecord(),
    )

    var uiState by rememberSaveable(
        stateSaver = Saver(
            save = { it.encodeNewMessageUiSaveable() },
            restore = {
                (decodeNewMessageUiSaveable(it) ?: seedDialogUiState()).copy(sending = sendToken != null)
            }
        )
    ) {
        mutableStateOf(seedDialogUiState())
    }
    // Original: target was remember(initialTarget) — reset on change, other fields kept.
    // Blank initialTarget never clobbers a restart-restored recipient (Refs #41 persistence leg).
    var appliedTarget by rememberSaveable { mutableStateOf(initialTarget) }
    LaunchedEffect(initialTarget) {
        if (initialTarget != appliedTarget) {
            appliedTarget = initialTarget
            if (initialTarget.isNotBlank()) uiState = uiState.copy(target = initialTarget)
        }
    }
    LaunchedEffect(senderId) {
        uiState = withComposerSender(uiState, senderId)
    }

    // Persist the started draft and its line write-through (Refs #41). Not while
    // it is being sent: a restart in between must not offer a second copy.
    LaunchedEffect(uiState.target, uiState.body, uiState.selectedAccountId, uiState.draftStarted, uiState.sending) {
        store.saveDialogRecord(uiState.draftRecordOrNull())
    }

    // Dismiss clears the persisted dialog draft so a reopened dialog starts fresh.
    val dismissWithClear = {
        store.saveDialogRecord(null)
        onDismiss()
    }

    val onSent: (NewMessageSendPayload, VoipMessageSendResult) -> Boolean = { payload, res ->
        sendToken = null
        when (res) {
            is VoipMessageSendResult.Dispatched -> {
                onOpenThread(payload.accountId, payload.target, res.threadKey)
                dismissWithClear()
                true
            }
            is VoipMessageSendResult.Failed -> if (res.mayHaveLeft) {
                // Staying open would invite a second copy; the thread shows the text as not confirmed.
                if (res.storedInThread) onOpenThread(payload.accountId, payload.target, "")
                dismissWithClear()
                false
            } else {
                uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendFailed(res.reason))
                true
            }
        }
    }
    DisposableEffect(Unit) {
        sendToken?.let { token ->
            if (!NewMessageSends.shared.attach(token, onSent)) {
                // The app was stopped meanwhile. Nobody knows the outcome: say so, keep the text.
                sendToken = null
                uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendFailed(notConfirmed))
            }
        }
        onDispose { sendToken?.let(NewMessageSends.shared::detach) }
    }

    // Sim-loss gate for the chosen sender (Refs #41); null for a SIP sender.
    fun computeNewMessageGate(): SimLossGate? {
        val accountId = uiState.selectedAccountId
        if (!accountId.startsWith("carrier:")) return null
        val chosenSubId = accountId.removePrefix("carrier:").toIntOrNull() ?: return null
        return simLossGateFor(chosenSubId, dialogContext, simInventory)
    }
    var showLinePicker by rememberSaveable { mutableStateOf(false) }

    // Registration resolved fresh each composition, as the original derived it.
    val effectiveState = uiState.copy(
        selectedRegistration = senderRegistrationKind(senderOptions, uiState.selectedAccountId)
    )
    val accountOptions = senderOptions.map { it.copy(isSelected = it.id == uiState.selectedAccountId) }

    val selectedOption = accountOptions.firstOrNull { it.isSelected }
    val selectedRegState = selectedOption?.let { sipStatuses[it.id]?.state }
        ?: RegistrationState.UNREGISTERED
    val selectedLabel = selectedOption?.label ?: "SIP"
    val offlineWarning = stringResource(
        R.string.msg_account_offline,
        selectedLabel,
        SipCallGuards.rawAccountState(selectedRegState, sipStatuses[effectiveState.selectedAccountId]?.detail)
    )

    // Not while a text is on its way: "not sent" would be a guess then.
    val gate = computeNewMessageGate()
    val isSimLossBlocked = gate is Blocked && !uiState.sending

    // Effective state for dialog: if sim-loss blocked, treat as not REGISTERED for send gating
    val dialogState = if (gate is Blocked && isSimLossBlocked) {
        effectiveState.copy(
            selectedRegistration = RegistrationKind.UNREGISTERED,
            // "Not confirmed" outranks it: the sim-loss words say "not sent".
            errorText = uiState.errorText.takeIf { it == notConfirmed } ?: gate.plain(dialogContext)
        )
    } else {
        effectiveState
    }

    // Only the user moves a started draft to another line: a chip, or the recovery picker.
    val onEvent: (NewMessageUiEvent) -> Unit = { event ->
        uiState = reduceNewMessageUiState(uiState, event)
        if (event is NewMessageUiEvent.AccountSelected) onSenderUsed(event.accountId)
    }

    NewMessageDialogUi(
        state = dialogState,
        accountOptions = accountOptions,
        // The warning is worded for SIP accounts; a lost SIM has its own reason.
        offlineWarningText = if (dialogState.showOfflineWarning && !isSimLossBlocked) offlineWarning else null,
        onEvent = onEvent,
        onSendClick = {
            val payload = dialogState.sendPayloadOrNull()
            // Re-check at send time: the SIM may have gone since the last render.
            val sendGate = computeNewMessageGate()
            if (payload != null && sendGate is Blocked) {
                uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendFailed(sendGate.plain(dialogContext)))
            } else if (payload != null) {
                uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendStarted)
                val token = NewMessageSends.shared.begin(payload, onSent)
                sendToken = token
                onSend(payload.accountId, payload.target, payload.body) { res ->
                    // Also when the dialog was closed meanwhile: the text left from this line (#820).
                    if (res is VoipMessageSendResult.Dispatched) onSenderUsed(payload.accountId)
                    NewMessageSends.shared.settle(token, res)
                }
            }
        },
        onDismiss = {
            sendToken?.let(NewMessageSends.shared::forget)
            dismissWithClear()
        },
        // Inside the dialog: beside it the button would lie behind the scrim.
        belowError = {
            // "Choose line" button when carrier+blocked (Refs #41)
            if (isSimLossBlocked) {
                androidx.compose.material3.TextButton(
                    onClick = { showLinePicker = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("messages_choose_line_new_message"),
                ) {
                    Text(
                        text = stringResource(R.string.choose_line),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    )

    // Line picker for sim-loss recovery (Refs #41)
    if (showLinePicker) {
        val availableLines = remember(simInventory) {
            AvailableLinesSnapshot(
                sims = simInventory.bindings.map { it.descriptor },
                sips = emptyList()
            )
        }
        LinePickerDialog(
            targetDisplay = uiState.target.ifEmpty { "recipient" },
            lines = availableLines,
            filterKind = LineTransportKind.SIM,
            onSelectLine = { chosenLine ->
                showLinePicker = false
                when (chosenLine) {
                    is CallLineId.Sim -> {
                        val subId = simInventory.bindings
                            .firstOrNull { it.descriptor.id == chosenLine }?.subscriptionId?.takeIf { it >= 0 }
                        subId?.let { newSubId ->
                            onEvent(NewMessageUiEvent.AccountSelected("carrier:$newSubId", RegistrationKind.REGISTERED))
                        }
                    }
                    else -> Unit
                }
            },
            onDismiss = { showLinePicker = false }
        )
    }
}
