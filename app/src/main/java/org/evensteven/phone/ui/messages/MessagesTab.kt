package org.evensteven.phone.ui.messages

import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.WindowInsets
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import java.io.File
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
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
import org.evensteven.phone.messaging.TextPeer
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.service.SipCallGuards
import org.evensteven.phone.sms.carrierFailureText
import org.evensteven.phone.sms.CarrierSmsHistoryHolder
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam
import org.evensteven.phone.sms.SmsRoleSupportHolder
import org.evensteven.smsprovider.SmsSubscriptionEligibility
import org.evensteven.smsprovider.SmsSubscriptionCandidate
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision
import org.evensteven.phone.data.SimInventory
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

/**
 * Which last message of each thread was already shown in the Messages
 * list. This is NOT a read flag: unread state stays with the SIP store
 * (`is_read`) and, for SIM threads, the phone provider's own read flag.
 * The seen record only tells NEW apart from UNREAD on the next list
 * visit, and survives restarts in per-thread keys like the composer store.
 */
interface SeenThreadStore {
    /** threadKey -> last message id recorded as seen in the list. */
    fun seenSnapshot(): Map<String, String>

    /** Record [lastMessageId] as seen for [threadKey]; blank ids store nothing. */
    fun saveSeen(threadKey: String, lastMessageId: String)
}

/** SharedPreferences-backed [SeenThreadStore] (composer-store pattern). */
class PrefsSeenThreadStore(context: android.content.Context) : SeenThreadStore {
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME, android.content.Context.MODE_PRIVATE
    )

    override fun seenSnapshot(): Map<String, String> =
        prefs.all.entries
            .filter { it.key.startsWith(PREFIX) }
            .mapNotNull { (key, value) ->
                (value as? String)?.takeIf { it.isNotEmpty() }
                    ?.let { key.removePrefix(PREFIX) to it }
            }.toMap()

    override fun saveSeen(threadKey: String, lastMessageId: String) {
        if (lastMessageId.isEmpty()) return
        prefs.edit().putString(PREFIX + threadKey, lastMessageId).apply()
    }

    private companion object {
        const val PREFS_NAME = "evensteven_messages_seen"
        const val PREFIX = "seen:"
    }
}

/** In-memory [SeenThreadStore] fakes use; also the process-restart simulation seam. */
class MemorySeenThreadStore : SeenThreadStore {
    private val seen = mutableMapOf<String, String>()

    override fun seenSnapshot(): Map<String, String> = seen.toMap()

    override fun saveSeen(threadKey: String, lastMessageId: String) {
        if (lastMessageId.isNotEmpty()) seen[threadKey] = lastMessageId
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
    attachedPicture ?: "",
)

/** Inverse of [NewMessageUiState.encodeNewMessageUiSaveable]; null on a wrong shape, never throws. */
fun decodeNewMessageUiSaveable(saved: List<String>?): NewMessageUiState? {
    // Six fields: saved by the text-only dialog. Seven: a picture waits in it (#1106).
    if (saved == null || saved.size !in 6..7) return null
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
        attachedPicture = saved.getOrNull(6)?.ifEmpty { null },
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

/** #1152 round4: delete only this delivery's unique cache file(s); never a prefix-wide sweep. */
private fun scopedShareCacheClear(context: Context, prefix: String) {
    runCatching {
        File(context.cacheDir, "mms").listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
    }
}

/** What to store of this dialog: only a started draft, and not one that is being sent. */
fun NewMessageUiState.draftRecordOrNull(): DialogDraftRecord? =
    if (draftStarted && !sending) {
        DialogDraftRecord(target = target, body = body, chosenLineId = selectedAccountId.ifEmpty { null })
    } else {
        null
    }

/** Eligibility candidates for texting come from active subscriptions, not from the call inventory. */
private fun simCandidates(context: Context): List<SmsSubscriptionCandidate> =
    org.evensteven.phone.sms.textSimCandidates(context)

/** Pre-send SIM-loss gate verdict for [chosenSubId] (Refs #41). */
private fun simLossGateFor(chosenSubId: Int, context: Context, simInventory: SimInventory): SimLossGate {
    val label = org.evensteven.phone.sms.textSimLines(context, simInventory)
        .firstOrNull { it.subscriptionId == chosenSubId }?.descriptor?.effectiveLabel
    val roleReadyNow = SmsRoleSupportHolder.actionFor(context) == org.evensteven.phone.ui.sms.SmsRoleAction.ALREADY_HELD
    val decision = SmsSubscriptionEligibility.decide(simCandidates(context), chosenSubId, roleReadyNow)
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
        // #1153: without the phone role every SIM is invisible, so "no
        // eligible SIM" names the cause and the fix instead of a bare
        // unavailable-line notice.
        SimLossReasonKind.NoneEligible ->
            if (org.evensteven.phone.telecom.DefaultDialerHelper.phoneRoleBlocksSimAccess(context)) {
                carrierFailureText(
                    VoipMessageSendResult.Failed("phone_role_not_held"),
                    context.getString(R.string.msg_status_failed),
                    context.getString(R.string.msg_status_not_confirmed),
                )
            } else {
                context.getString(R.string.messages_sim_unavailable, label)
            }
        else -> context.getString(R.string.messages_sim_unavailable, label)
    }
}

@Composable
fun MessagesTab(
    conversations: List<VoipConversation>,
    listState: LazyListState,
    previousNewestKey: MutableState<String?>,
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>,
    onOpenConversation: (VoipConversation) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onComposeNew: () -> Unit,
    seenStore: SeenThreadStore = PrefsSeenThreadStore(LocalContext.current)
) {
    val carrierLabel = stringResource(org.evensteven.phone.R.string.sim_badge)
    // One snapshot per list visit (this tab is composed only while the
    // Messages tab is selected): NEW means "not the last message recorded
    // as seen at the previous visit". Frozen for the visit, so a text
    // arriving while the list is open reads NEW here and UNREAD next time.
    val visitSeen = remember { seenStore.seenSnapshot() }
    val contactNames = rememberContactNames(remember(conversations) { conversations.flatMap(TextPeer::addresses) })
    val items = remember(conversations, sipAccounts, sipStatuses, carrierLabel, visitSeen, contactNames) {
        conversations.toThreadListItems(
            sipAccounts, sipStatuses, carrierLabel,
            seenLastMessageIdByThread = visitSeen,
            contactOf = contactNames::get,
        )
    }
    // Record what this visit showed, per thread, for the next visit.
    // Per-key writes: a still-loading or empty list erases nothing.
    LaunchedEffect(items) {
        items.forEach { seenStore.saveSeen(it.threadKey, it.lastMessageId) }
    }
    val hasEnabledSip = remember(sipAccounts) { hasEnabledSipAccount(sipAccounts) }

    ThreadList(
        items = items,
        listState = listState,
        previousNewestKey = previousNewestKey,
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
    /** The thread key each time this thread comes on screen, null each time it leaves it. */
    onActiveThreadChanged: (String?) -> Unit,
    onDismiss: () -> Unit,
    /** A text sent from another line is in that line's thread: show it there. */
    onSentInOtherThread: (threadKey: String) -> Unit = {},
    store: ComposerSimLossStore = PrefsComposerSimLossStore(LocalContext.current),
    eventsSink: EvenStevenEventSinkSeam
) {
    val context = LocalContext.current
    val app = org.evensteven.phone.EvenStevenApp.instance
    val withCounterJoinOffer = rememberCounterJoinOffer(app)
    val pictureRevision by app.providerMessages.pictureRevision.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    val issues = remember(context) { org.evensteven.phone.ui.components.loadProviderIssues(context) }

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
    // Candidates exactly like the carrier send stack builds them now: active
    // subscriptions through textSimCandidates, so a SIM the call inventory
    // cannot name still gates correctly without the phone role (#1299 merge).
    val simLossGate by remember(conversation, simInventory, effectiveState.draft) {
        mutableStateOf<SimLossGate?>(null)
    }

    // Helper to compute the gate synchronously when needed (declared before the
    // latch so restore/seed can re-derive; takes the override explicitly and
    // never reads the latch, so re-derivation cannot see half-restored state).
    fun computeSimLossGateFor(overrideLineId: String?): SimLossGate? {
        if (!isCarrier || isBlockedThread) return null
        // Unparseable bound SIM id: fail closed like a stale selection.
        val baseSubId = conversation.accountId.removePrefix("carrier:").toIntOrNull()
            ?: return Blocked(SimLossReasonKind.SelectionStale, selectedSubscriptionId = null, lineLabel = null)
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

    // Counter-join receive presentation (#747): SIP threads render the joiner
    // presentation of the stored rows (joined set -> one bubble at piece 1,
    // incomplete sets keep every piece with its counter); carrier/MMS/blocked
    // threads keep the plain row mapping untouched. Participation is filtered
    // per row (incoming SIP_SIMPLE only), so mixed threads keep every
    // provider-route row as an individual bubble in order.
    val joins = !isCarrier && !isBlockedThread && !conversation.threadKey.startsWith("mms:")
    val joinStages = rememberJoinStages(conversation.threadKey, messages, joins)
    val contactNames = rememberContactNames(remember(conversation) { TextPeer.addresses(conversation) })
    val peer = remember(conversation, messages, contactNames) {
        // An outgoing row carries our copy of the name; the latest incoming one has what was sent.
        val received = messages.lastOrNull {
            it.direction == VoipMessageDirection.INCOMING && it.transport == VoipMessageTransport.SIP_SIMPLE
        }
        TextPeer.of(
            contactNames::get,
            if (received == null) conversation else conversation.copy(
                remoteDisplayName = received.remoteDisplayName,
                transport = VoipMessageTransport.SIP_SIMPLE,
            ),
        )
    }
    val peerTitle = peer.title ?: conversation.remoteDisplayName
    val messageItems = remember(messages, joins, joinStages, contactNames) {
        if (joins) {
            messages.toJoinPresentedItems(joinStages)
        } else {
            messages.toMessageItems().map { item ->
                if (item.isOutgoing) item
                else item.copy(body = TextPeer.groupBody(contactNames::get, conversation.remoteAddress, item.body))
            }
        }
    }

    DisposableEffect(conversation.threadKey) {
        onDispose { shown.set(false) }
    }
    // #1155: Home and the screen lock stop the activity but keep this sheet composed.
    // The thread is on screen only while the activity is started, so that a text
    // arriving in between gives its notice and stays unread.
    LifecycleStartEffect(conversation.threadKey) {
        onActiveThreadChanged(conversation.threadKey)
        onStopOrDispose { onActiveThreadChanged(null) }
    }

    // Issue #1118: scroll only when the user is already at the bottom, or when
    // their own outgoing message just landed; never on delete or same-size
    // updates. The decision is captured during composition (before the new
    // items layout) so `canScrollForward` still reflects the pre-insert
    // position, mirroring the #837 capture-before-layout pattern in RecentsTab.
    ConversationScrollToBottom(
        items = messageItems,
        listState = listState,
        threadKey = conversation.threadKey
    )

    // #973: the keyboard shrinks the list; keep the newest message in view.
    val imeShown = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    LaunchedEffect(imeShown) {
        if (imeShown && messageItems.isNotEmpty()) {
            kotlinx.coroutines.delay(300)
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
                title = peerTitle,
                sentName = peer.sentName,
                headerSubtitle = threadHeaderSubtitle(
                    accountLabel = if (isCarrier) stringResource(R.string.sim_badge) else account?.effectiveLabel,
                    remoteAddress = conversation.remoteAddress
                ),
                registrationKind = regState.toRegistrationKind(),
                bannerText = if (online) null else offlineBanner,
                canCall = effectiveState.canCall && !isCarrier,
                items = messageItems,
                rearranging = joinStages.isNotEmpty(),
                listState = listState,
                isOnline = online,
                onCall = {
                    onCallPeer(conversation.accountId, conversation.remoteAddress, conversation.remoteDisplayName)
                },
                onDeleteThread = onDeleteThread,
                canDeleteThread = !isBlockedThread,
                threadKey = conversation.threadKey,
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
                providerName = refusalProviderName(account),
                providerIssues = issues,
                myNumber = remember(conversation.accountId) { app.sipAccountRepository.getVoipMsDid(conversation.accountId) },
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
                    // #1153: a role-absent retry must name the cause before any
                    // carrier retry is attempted; a blocked retry leaves the row.
                    val gate = computeSimLossGate()
                    if (gate is Blocked) {
                        blockSend(gate)
                        return@retry
                    }
                    if (isCarrier && item.id.startsWith("mms:")) {
                        Thread {
                            val retryResult = org.evensteven.phone.sms.CarrierSmsHistoryHolder.retryPictureSend(context, item.id)
                            if (retryResult !is org.evensteven.phone.messaging.VoipMessageSendResult.Dispatched) {
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    // #1153 sibling: a lost-role refusal names
                                    // itself; other refusals keep generic words.
                                    val notSent = context.getString(R.string.messages_mms_picture_not_sent)
                                    val words = when (val failure = retryResult as? org.evensteven.phone.messaging.VoipMessageSendResult.Failed) {
                                        null -> notSent
                                        else -> when (failure.reason) {
                                            "sms_role_not_held", "phone_role_not_held" -> carrierFailureText(
                                                failure,
                                                context.getString(R.string.msg_status_failed),
                                                context.getString(R.string.msg_status_not_confirmed),
                                            )
                                            else -> notSent
                                        }
                                    }
                                    Toast.makeText(context, words, Toast.LENGTH_SHORT).show()
                                    eventsSink.text(kind = "toast", text = words)
                                }
                            }
                        }.start()
                        return@retry
                    }
                    if (isCarrier) {
                        // The new attempt replaces the failed bubble.
                        if (!org.evensteven.phone.sms.CarrierSmsHistoryHolder.takeFailed(context, item.id)) return@retry
                    }
                    // #747: the row of a long text holds the whole text, so a
                    // retry always resends all pieces, never one of them.
                    // An earlier "not sent" must not outlive this attempt; the draft stays.
                    threadState = reduceThreadUiState(threadState, ThreadUiEvent.SendSucceeded(clearDraftOnSuccess = false))
                    val sentFrom = sendAccountId()
                    onSend(
                        sentFrom,
                        conversation.remoteAddress,
                        item.body,
                        conversation.remoteDisplayName
                    ) { res ->
                        // A refused retry that stored no new row keeps the failed bubble and its text.
                        val kept = !isCarrier && res is VoipMessageSendResult.Failed && !res.storedInThread
                        if (!isCarrier && !kept) onDeleteMessage(item.id)
                        threadState = reduceThreadUiState(
                            threadState,
                            if (kept) {
                                ThreadUiEvent.SendFailed((res as VoipMessageSendResult.Failed).reason)
                            } else {
                                // The failed row is gone: without a new row the text must come back.
                                ThreadUiEvent.SendSettled(item.body, res.seenFromThread(sentFrom, conversation.accountId).toSendOutcome())
                            }
                        )
                        settleLineChoice(sentFrom, res)
                        shown.get()
                    }
                }
            )

            val simPictures = conversation.transport == org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS &&
                !isBlockedThread
            val linePictures = !simPictures && conversation.transport != org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS &&
                app.providerMessages.isReady(conversation.accountId)
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            // #1080 attach-warn gate: provider picture sends warn before leaving,
            // on whichever path Send takes them (picking only attaches since #974).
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
            // #974: picking only attaches; the picture leaves on Send.
            val pick = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
            ) { picked ->
                if (picked != null) {
                    if (linePictures) {
                        val accountId = conversation.accountId
                        val doSend: () -> Unit = {
                            threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureAttached(picked.toString()))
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
                                warnDialog = state.copy(otherNumber = conversation.remoteAddress)
                            }
                        }
                    } else {
                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureAttached(picked.toString()))
                    }
                }
            }
            if (simPictures || linePictures) {
                androidx.compose.material3.TextButton(
                    onClick = {
                        pick.launch(
                            androidx.activity.result.PickVisualMediaRequest(
                                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo,
                            ),
                        )
                    },
                    enabled = !threadState.sendingPicture,
                    modifier = if (simPictures) {
                        Modifier.testTag("messages_add_picture")
                    } else {
                        Modifier.testTag("line_messages_add_picture")
                    },
                ) { androidx.compose.material3.Text(stringResource(R.string.messages_mms_add_picture)) }
            }

            val sendAttached = attached@{ picked: android.net.Uri ->
                // A second tap before recomposition must not send twice.
                if (threadState.sendingPicture) return@attached
                val words = effectiveState.draftForSendOrNull().orEmpty()
                threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureSendStarted)
                if (simPictures) {
                    // Refs #41: the SIM is checked when Send is tapped, not when the picture was picked.
                    val gate = computeSimLossGate()
                    if (gate !is Sendable) {
                        // Unparseable ids fail closed on the Blocked path with a reason.
                        val block = gate as? Blocked ?: Blocked(SimLossReasonKind.SelectionStale, selectedSubscriptionId = null, lineLabel = null)
                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureSendSettled(words, SendOutcome.Failed(block.plain(context))))
                        blockSend(block)
                        return@attached
                    }
                    val sub = sendAccountId().removePrefix("carrier:").toIntOrNull() ?: -1
                    Thread {
                        // #1150: an oversize animated GIF must not leave silently as a still JPEG.
                        val textBytes = words.takeIf(String::isNotBlank)?.toByteArray()?.size ?: 0
                        if (runCatching { GifStillNotice.stillOnlyNow(context, picked.toString(), textBytes, sub) }.getOrElse { false }) {
                            val notice = context.getString(R.string.messages_mms_gif_still_notice)
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureSendSettled(words, SendOutcome.Failed(notice)))
                            }
                        } else if (runCatching { VideoSendGate.tooLargeNow(context, picked.toString(), textBytes, sub) }.getOrElse { false }) {
                            // #1151: an oversize video cannot go out byte-identical at all: refuse
                            // before the carrier path is touched, nothing leaves.
                            val notice = context.getString(R.string.messages_mms_video_too_large)
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureSendSettled(words, SendOutcome.Failed(notice)))
                            }
                        } else {
                            val result = org.evensteven.phone.sms.CarrierSmsHistoryHolder.sendPicture(
                                context, sub, conversation.remoteAddress, picked, words,
                            )
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                val notSent = context.getString(R.string.messages_mms_picture_not_sent)
                                // #1153: a role-absent refusal names the cause and
                                // the fix; every other failure keeps the generic words.
                                val failedReason = when (val failure = result as? org.evensteven.phone.messaging.VoipMessageSendResult.Failed) {
                                    null -> null
                                    else -> when (failure.reason) {
                                        "sms_role_not_held", "phone_role_not_held" -> carrierFailureText(
                                            failure,
                                            context.getString(R.string.msg_status_failed),
                                            context.getString(R.string.msg_status_not_confirmed),
                                        )
                                        else -> notSent
                                    }
                                }
                                threadState = reduceThreadUiState(
                                    threadState,
                                    ThreadUiEvent.PictureSendSettled(
                                        words,
                                        if (result is org.evensteven.phone.messaging.VoipMessageSendResult.Dispatched) {
                                            SendOutcome.Dispatched()
                                        } else {
                                            SendOutcome.Failed(failedReason ?: notSent)
                                        },
                                    ),
                                )
                                if (result !is org.evensteven.phone.messaging.VoipMessageSendResult.Dispatched) {
                                    Toast.makeText(context, failedReason ?: notSent, Toast.LENGTH_SHORT).show()
                                    eventsSink.text(kind = "toast", text = failedReason ?: notSent)
                                }
                            }
                        }
                    }.start()
                } else {
                    // Closing the sheet after Send must not drop the picture.
                    scope.launch(NonCancellable, start = CoroutineStart.UNDISPATCHED) {
                        val picture = withContext(Dispatchers.IO) { readPictureForSending(context, picked) }
                        val res = app.callCoordinator.sendPictures(
                            conversation.accountId, conversation.remoteAddress, words,
                            conversation.remoteDisplayName, listOfNotNull(picture),
                        )
                        val outcome = res.toSendOutcome()
                        threadState = reduceThreadUiState(
                            threadState,
                            ThreadUiEvent.PictureSendSettled(words, outcome),
                        )
                        // With the sheet gone nothing else would say the picture was not sent.
                        if (outcome is SendOutcome.Failed && !shown.get()) {
                            val notSent = context.getString(R.string.messages_mms_picture_not_sent)
                            Toast.makeText(context, notSent, Toast.LENGTH_SHORT).show()
                            eventsSink.text(kind = "toast", text = notSent)
                        }
                    }
                }
            }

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
                        finalMessage = issue.supportMessage,
                        onDismiss = { supportIssue = null }
                    )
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

            val gifStillNotice by produceState<String?>(null, composerState.attachedPicture, composerState.draft, composerState.sendError, simLossLatch.chosenLineId) {
                value = if (simPictures && composerState.attachedPicture != null && composerState.sendError == null) {
                    val sub = sendAccountId().removePrefix("carrier:").toIntOrNull() ?: -1
                    val textBytes = effectiveState.draftForSendOrNull()?.toByteArray()?.size ?: 0
                    if (GifStillNotice.stillOnly(context, composerState.attachedPicture, textBytes, sub)) {
                        context.getString(R.string.messages_mms_gif_still_notice)
                    } else null
                } else null
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
            ) {
                MessageComposer(
                    state = composerState,
                    gifStillNotice = gifStillNotice,
                    onDraftChanged = { text ->
                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.DraftChanged(text))
                        if (isSimLossBlocked) {
                            simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnDraftChanged)
                        }
                    },
                    onRemovePicture = {
                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(false))
                    },
                    onSend = {
                        val attached = composerState.attachedPicture
                        val text = composerState.draftForSendOrNull()
                        if (attached != null) {
                            if (composerState.canSend) sendAttached(android.net.Uri.parse(attached))
                        } else if (text != null) {
                            // Re-check gate at send time (Refs #41)
                            val sendGate = computeSimLossGate()
                            if (sendGate is Blocked) {
                                blockSend(sendGate)
                            } else {
                                val sentFrom = sendAccountId()
                                withCounterJoinOffer(sentFrom, conversation.remoteAddress, text) { chosen, offerSettled ->
                                    threadState = reduceThreadUiState(threadState, ThreadUiEvent.SendStarted)
                                    onSend(
                                        sentFrom,
                                        conversation.remoteAddress,
                                        chosen,
                                        conversation.remoteDisplayName
                                    ) { res ->
                                        offerSettled(res)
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
        val textSims = remember(simInventory) { org.evensteven.phone.sms.textSimLines(context, simInventory) }
        val availableLines = remember(textSims) {
            AvailableLinesSnapshot(
                sims = textSims.map { it.descriptor },
                sips = emptyList()
            )
        }
        LinePickerDialog(
            targetDisplay = peerTitle,
            lines = availableLines,
            filterKind = LineTransportKind.SIM,
            onSelectLine = { chosenLine ->
                showLinePicker = false
                when (chosenLine) {
                    is CallLineId.Sim -> {
                        // Find the subscriptionId for this SIM
                        val subId = textSims.firstOrNull { it.descriptor.id == chosenLine }?.subscriptionId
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
            originalPieces = remember(messages, selected.id) { messages.originalPiecesOf(selected) },
            showDelete = !isBlockedThread,
            onCopy = { item ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("SIP Message", item.body))
                val copied = context.getString(R.string.messages_copied)
                Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                eventsSink.text(kind = "toast", text = copied)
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

/**
 * Issue #1118 scroll wiring for one open conversation: jump to the bottom only
 * when the decision says so. Extracted from [MessageThreadSheet] so the list
 * host in the androidTest can drive it with a hoisted [listState]; production
 * wiring (same arguments, same place in composition) is unchanged.
 */
@Composable
internal fun ConversationScrollToBottom(
    items: List<MessageItemUi>,
    listState: LazyListState,
    threadKey: String
) {
    val previousMessageSize = remember(threadKey) { mutableStateOf<Int?>(null) }
    // Newest-message identity before this composition (id/timestamp/content),
    // recorded when the scroll effect last ran.
    val previousNewest = remember(threadKey) { mutableStateOf<Triple<String, Long, String>?>(null) }
    val newestIdentity: Triple<String, Long, String>? =
        items.lastOrNull()?.let { Triple(it.id, it.timestampMs, it.body) }
    // Past the 200-message window the count no longer grows when a message
    // arrives (oldest drops out), so count growth alone cannot trigger the
    // scroll: the trigger key is the newest-message identity change.
    val newestChanged = previousNewest.value != newestIdentity
    val previousNewestGone =
        previousNewest.value?.first?.let { id -> items.none { it.id == id } } ?: false
    // Captured during COMPOSITION (before the new items layout) so
    // `canScrollForward` still reflects the pre-insert position: keyed retention
    // shifts firstVisibleItemIndex after layout, which would hide "was at bottom".
    val shouldScrollToBottom = remember(threadKey, items.size, newestIdentity) {
        conversationScrollDecision(
            previousSize = previousMessageSize.value,
            newSize = items.size,
            wasAtBottom = !listState.canScrollForward,
            lastItemIsOwn = items.lastOrNull()?.isOutgoing == true,
            newestChanged = newestChanged,
            previousNewestGone = previousNewestGone
        )
    }
    LaunchedEffect(threadKey, items.size, newestIdentity) {
        // Record before animating: a change landing while this effect is
        // suspended must still compare against what it replaced.
        previousMessageSize.value = items.size
        previousNewest.value = newestIdentity
        if (shouldScrollToBottom) {
            listState.animateScrollToItem(items.lastIndex)
            kotlinx.coroutines.delay(500) // pictures load after the first layout
            listState.scrollToItem(items.lastIndex, Int.MAX_VALUE / 2)
        }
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
    /**
     * Whether [accountId] can carry a picture (#1106): a SIM always can (the
     * SIM-loss gate still decides at Send), a SIP line only with its provider
     * service — the same rule the conversation sheet applies today.
     */
    pictureLineReady: (accountId: String) -> Boolean = { it.startsWith("carrier:") },
    /** The outcome may come later; `onResult` answers false when this dialog is no longer shown. */
    onSend: (accountId: String, target: String, body: String, pictureUri: String?, onResult: (VoipMessageSendResult) -> Boolean) -> Unit,
    onOpenThread: (accountId: String, target: String, threadKey: String) -> Unit,
    onDismiss: () -> Unit,
    store: ComposerSimLossStore = PrefsComposerSimLossStore(LocalContext.current),
    /** #1152: a shared picture pre-attached at open; nothing leaves until Send. */
    initialPictureUri: String? = null,
    initialCaption: String? = null,
    /** #1152 round3: this share delivery's id; marks share-initiated even without fields. */
    initialShareId: String? = null
) {
    val withCounterJoinOffer = rememberCounterJoinOffer(org.evensteven.phone.EvenStevenApp.instance)
    val dialogContext = LocalContext.current

    // Carrier (SIM) options have no SIP registration: the role gate at send
    // time is authoritative, so they present as REGISTERED for canSend.
    // Only SIMs that are there now: a gone SIM must not remain sendable (Refs #41).
    val senderOptions = remember(sipAccounts, sipStatuses, carrierOptions, simInventory) {
        val availableSims = org.evensteven.phone.sms.textSimLines(dialogContext, simInventory)
            .map { "carrier:${it.subscriptionId}" }.toSet()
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

    /** #1152: a share pre-attaches its picture and carries its caption words into a fresh dialog. */
    fun seededDialogState(): NewMessageUiState {
        // #1152 D4: a share-initiated dialog starts fresh — empty recipient, caption
        // words in the body — regardless of any stored draft; normal dialogs keep
        // the draft restore unchanged.
        val shareInitiated = initialPictureUri != null || initialCaption != null || initialShareId != null
        val base = if (shareInitiated) {
            seedNewMessageUiState(
                fresh = withComposerSender(initialNewMessageUiState(sipAccounts, sipStatuses, ""), senderId),
                record = null,
            )
        } else {
            seedDialogUiState()
        }
        var out = base
        if (initialPictureUri != null) {
            out = out.copy(attachedPicture = initialPictureUri, draftStarted = true)
        }
        if (initialCaption != null && out.body.isBlank()) {
            out = out.copy(body = initialCaption)
        }
        return out
    }

    // #1152 D2: the saveable dialog state is keyed on the share identity, so a NEW
    // share (different uri, words or delivery) re-seeds fresh and the latest share
    // wins visibly; the same identity resharing an open dialog keeps its state.
    val shareIdentity = (initialPictureUri ?: "") + "|" + (initialCaption ?: "") + "|" + (initialShareId ?: "")
    var uiState by rememberSaveable(
        shareIdentity,
        stateSaver = Saver(
            save = { it.encodeNewMessageUiSaveable() },
            restore = {
                (decodeNewMessageUiSaveable(it) ?: seededDialogState()).copy(sending = sendToken != null)
            }
        )
    ) {
        mutableStateOf(seededDialogState())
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

    /** #1152 round5: this delivery's unique cache prefix; null outside a share. */
    val sharePrefix = initialShareId?.take(12)?.let { "share_picture_${it}." }

    fun clearShareScopedTerminal() {
        sharePrefix?.let { scopedShareCacheClear(dialogContext, it) }
    }

    val onSent: (NewMessageSendPayload, VoipMessageSendResult) -> Boolean = { payload, res ->
        sendToken = null
        when (res) {
            is VoipMessageSendResult.Dispatched -> {
                onOpenThread(payload.accountId, payload.target, res.threadKey)
                // #1152 round5: terminal send — outcome settled and read done, so the
                // share cache file goes now (immediate, no hook); retryable failure below keeps it.
                clearShareScopedTerminal()
                dismissWithClear()
                true
            }
            is VoipMessageSendResult.Failed -> if (res.mayHaveLeft) {
                // Staying open would invite a second copy; the thread shows the text as not confirmed.
                if (res.storedInThread) onOpenThread(payload.accountId, payload.target, "")
                clearShareScopedTerminal()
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

    // #1106: picking only attaches the picture, exactly as in a conversation (#974).
    val pickPicture = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { picked ->
        if (picked != null) onEvent(NewMessageUiEvent.PictureAttached(picked.toString()))
    }

    val gifStillNotice by produceState<String?>(null, uiState.attachedPicture, uiState.body, uiState.selectedAccountId) {
        value = if (uiState.attachedPicture != null && uiState.selectedAccountId.startsWith("carrier:")) {
            val sub = uiState.selectedAccountId.removePrefix("carrier:").toIntOrNull() ?: -1
            val textBytes = uiState.body.trim().toByteArray().size
            if (GifStillNotice.stillOnly(dialogContext, uiState.attachedPicture, textBytes, sub)) {
                dialogContext.getString(R.string.messages_mms_gif_still_notice)
            } else null
        } else null
    }

    val videoTooLargeNotice by produceState<String?>(null, uiState.attachedPicture, uiState.body, uiState.selectedAccountId) {
        value = if (uiState.attachedPicture != null && uiState.selectedAccountId.startsWith("carrier:")) {
            val sub = uiState.selectedAccountId.removePrefix("carrier:").toIntOrNull() ?: -1
            val textBytes = uiState.body.takeIf(String::isNotBlank)?.toByteArray()?.size ?: 0
            if (VideoSendGate.tooLarge(dialogContext, uiState.attachedPicture, textBytes, sub)) {
                dialogContext.getString(R.string.messages_mms_video_too_large)
            } else null
        } else null
    }

    val targets = remember(uiState.target) { TextPeer.members(uiState.target.replace(',', ';')) }
    val targetNames = rememberContactNames(targets)

    NewMessageDialogUi(
        targetContactName = targets.mapNotNull(targetNames::get).joinToString(", ").ifEmpty { null },
        state = dialogState,
        accountOptions = accountOptions,
        gifStillNotice = gifStillNotice,
        videoTooLargeNotice = videoTooLargeNotice,
        // #1143: the recovery picker offers SIM lines, so the window wording must not say SIP-only.
        simRecoveryPickerOffered = isSimLossBlocked,
        // The warning is worded for SIP accounts; a lost SIM has its own reason.
        offlineWarningText = if (dialogState.showOfflineWarning && !isSimLossBlocked) offlineWarning else null,
        onEvent = onEvent,
        onSendClick = {
            val payload = dialogState.sendPayloadOrNull()
            // Re-check at send time: the SIM may have gone since the last render.
            val sendGate = computeNewMessageGate()
            if (payload != null && sendGate is Blocked) {
                uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendFailed(sendGate.plain(dialogContext)))
            } else if (payload != null && payload.pictureUri != null && !payload.accountId.startsWith("carrier:") &&
                !pictureLineReady(payload.accountId)
            ) {
                // A SIP line without its picture service: say so and keep the picture for a retry (#1106).
                uiState = reduceNewMessageUiState(
                    uiState,
                    NewMessageUiEvent.SendFailed(dialogContext.getString(R.string.messages_mms_picture_not_sent)),
                )
            } else if (payload != null) {
                withCounterJoinOffer(payload.accountId, payload.target, payload.body) { chosen, offerSettled ->
                    uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendStarted)
                    val token = NewMessageSends.shared.begin(payload.copy(body = chosen), onSent)
                    sendToken = token
                    onSend(payload.accountId, payload.target, chosen, payload.pictureUri) { res ->
                        offerSettled(res)
                        // Also when the dialog was closed meanwhile: the text left from this line (#820).
                        if (res is VoipMessageSendResult.Dispatched) onSenderUsed(payload.accountId)
                        NewMessageSends.shared.settle(token, res)
                    }
                }
            }
        },
        onDismiss = {
            // #1152 round4: evaluate before forget — a forgotten send still settles,
            // so an in-flight send defers its cache clear to that settle.
            val token = sendToken
            val deliveryPrefix = initialShareId?.take(12)?.let { "share_picture_${it}." }
            val outstanding = token != null && NewMessageSends.shared.isOutstanding(token)
            if (outstanding) {
                NewMessageSends.shared.onTokenSettle(token) {
                    deliveryPrefix?.let { scopedShareCacheClear(dialogContext, it) }
                }
            } else {
                deliveryPrefix?.let { scopedShareCacheClear(dialogContext, it) }
            }
            token?.let(NewMessageSends.shared::forget)
            dismissWithClear()
        },
        showAddPicture = pictureLineReady(uiState.selectedAccountId),
        onAddPicture = {
            pickPicture.launch(
                androidx.activity.result.PickVisualMediaRequest(
                    androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo,
                ),
            )
        },
        onRemovePicture = { onEvent(NewMessageUiEvent.PictureRemoved) },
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
        val textSims = remember(simInventory) { org.evensteven.phone.sms.textSimLines(dialogContext, simInventory) }
        val availableLines = remember(textSims) {
            AvailableLinesSnapshot(
                sims = textSims.map { it.descriptor },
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
                        val subId = textSims.firstOrNull { it.descriptor.id == chosenLine }?.subscriptionId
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
