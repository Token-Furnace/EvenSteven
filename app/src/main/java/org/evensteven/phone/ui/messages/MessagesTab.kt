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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.SideEffect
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
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.model.registrationStateLabelRes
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
 * Saveable encoding of [NewMessageUiState]: the four text fields plus the
 * registration kind by stable name. [selectedRegistration] is re-derived by the
 * wiring on every render, so an unknown renamed enum falls back to UNREGISTERED
 * instead of throwing (precedent: the persisted settings enum pattern).
 */
fun NewMessageUiState.encodeNewMessageUiSaveable(): List<String> = listOf(
    selectedAccountId,
    target,
    body,
    errorText ?: "",
    selectedRegistration.name,
)

/** Inverse of [NewMessageUiState.encodeNewMessageUiSaveable]; null on a wrong shape, never throws. */
fun decodeNewMessageUiSaveable(saved: List<String>?): NewMessageUiState? {
    if (saved == null || saved.size != 5) return null
    val registration = RegistrationKind.entries.firstOrNull { it.name == saved[4] }
        ?: RegistrationKind.UNREGISTERED
    return NewMessageUiState(
        selectedAccountId = saved[0],
        target = saved[1],
        body = saved[2],
        errorText = saved[3].ifEmpty { null },
        selectedRegistration = registration,
    )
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
    val roleReadyNow = SmsRoleSupportHolder.actionFor(context) == org.evensteven.phone.sms.SmsRoleAction.ALREADY_HELD
    val decision = SmsSubscriptionEligibility.decide(simCandidates(simInventory, context), chosenSubId, roleReadyNow)
    return simLossBlock(decision, chosenSubId, label)
}

/** Plain-words reason for a sim-loss block, naming the chosen line (Refs #41). */
private fun Blocked.plain(context: Context): String {
    val label = lineLabel ?: context.getString(R.string.sim_badge)
    return when (reasonKind) {
        is SimLossReasonKind.NotReady -> context.getString(R.string.route_err_no_line)
        SimLossReasonKind.AmbiguousRequiresChoice -> context.getString(R.string.route_err_no_line)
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
    onSend: (accountId: String, target: String, body: String, displayName: String) -> VoipMessageSendResult,
    carrierSend: (accountId: String, target: String, body: String, displayName: String, onResult: (VoipMessageSendResult) -> Unit) -> Unit = { _, _, _, _, onResult ->
        onResult(VoipMessageSendResult.Failed("carrier_send_unavailable"))
    },
    onCallPeer: (accountId: String, target: String, displayName: String) -> Unit,
    onDeleteMessage: (messageId: String) -> Unit,
    onDeleteThread: () -> Unit,
    onActiveThreadChanged: (String?) -> Unit,
    onDismiss: () -> Unit,
    store: ComposerSimLossStore = PrefsComposerSimLossStore(LocalContext.current)
) {
    val context = LocalContext.current
    val app = org.evensteven.phone.EvenStevenApp.instance
    val pictureRevision by app.providerMessages.pictureRevision.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()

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
    val effectiveState = threadState.copy(isOnline = online)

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

    // Applies one carrier send outcome (posted back off-thread) honestly: a
    // sim-loss category becomes plain words naming the chosen line; the draft
    // is cleared only on real dispatch (Refs #41).
    fun applyCarrierResult(res: VoipMessageSendResult) {
        val plain = if (res is VoipMessageSendResult.Failed) {
            val chosen = simLossLatch.chosenLineId?.removePrefix("carrier:")?.toIntOrNull()
            val label = chosen?.let { sub ->
                simInventory.bindings.firstOrNull { it.subscriptionId == sub }?.descriptor?.effectiveLabel
            }
            mapCategory(res.reason, label)?.plain(context)
        } else null
        if (plain != null) {
            threadState = reduceThreadUiState(threadState, ThreadUiEvent.SendFailed(plain))
        } else {
            threadState = reduceThreadUiState(
                threadState,
                ThreadUiEvent.SendOutcomeReceived(
                    outcome = res.toSendOutcome(),
                    clearDraftOnSuccess = true
                )
            )
        }
    }
    var showLinePicker by rememberSaveable { mutableStateOf(false) }

    // Compute the gate for carrier threads whenever draft or simInventory changes.
    LaunchedEffect(Unit) {
        // No-op to trigger recomposition when dependencies change.
    }

    val messageItems = remember(messages) { messages.toMessageItems() }

    DisposableEffect(conversation.threadKey) {
        onActiveThreadChanged(conversation.threadKey)
        onDispose { onActiveThreadChanged(null) }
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
        R.string.route_err_sip_offline,
        account?.effectiveLabel ?: "SIP",
        stringResource(registrationStateLabelRes(regState.labelKey))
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
                    if (isCarrier) {
                        // The new attempt replaces the failed bubble.
                        if (!org.evensteven.phone.sms.CarrierSmsHistoryHolder.takeFailed(context, item.id)) return@retry
                        // Check sim-loss gate before retry (Refs #41)
                        val gate = computeSimLossGate()
                        when (gate) {
                            is Sendable -> {
                                val retryAccountId = simLossLatch.chosenLineId ?: conversation.accountId
                                carrierSend(
                                    retryAccountId,
                                    conversation.remoteAddress,
                                    item.body,
                                    conversation.remoteDisplayName
                                ) { res ->
                                    val success = res is VoipMessageSendResult.Dispatched
                                    simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnSendDispatched(success))
                                    val plain = if (res is VoipMessageSendResult.Failed) {
                                        val labelSub = (simLossLatch.chosenLineId ?: conversation.accountId).removePrefix("carrier:").toIntOrNull()
                                        val label = simInventory.bindings
                                            .firstOrNull { it.subscriptionId == labelSub }
                                            ?.descriptor?.effectiveLabel
                                        mapCategory(res.reason, label)?.plain(context)
                                    } else null
                                    if (plain != null) {
                                        threadState = reduceThreadUiState(threadState, ThreadUiEvent.SendFailed(plain))
                                    } else {
                                        threadState = reduceThreadUiState(
                                            threadState,
                                            ThreadUiEvent.SendOutcomeReceived(
                                                outcome = res.toSendOutcome(),
                                                clearDraftOnSuccess = false
                                            )
                                        )
                                    }
                                    if (success) simLossLatch = simLossLatch.copy(chosenLineId = null)
                                }
                            }
                            is Blocked -> {
                                // Blocked: show plain reason, keep draft, no send attempt
                                val block = gate as Blocked
                                simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnBlocked(block))
                                threadState = reduceThreadUiState(
                                    threadState,
                                    ThreadUiEvent.SendFailed(block.plain(context))
                                )
                            }
                            null -> {
                                // SIP thread retry: original unconditional send (Refs #41 keeps it)
                                val res = onSend(
                                    conversation.accountId,
                                    conversation.remoteAddress,
                                    item.body,
                                    conversation.remoteDisplayName
                                )
                                threadState = reduceThreadUiState(
                                    threadState,
                                    ThreadUiEvent.SendOutcomeReceived(
                                        outcome = res.toSendOutcome(),
                                        clearDraftOnSuccess = false
                                    )
                                )
                            }
                        }
                    } else {
                        onDeleteMessage(item.id)
                        val res = onSend(
                            conversation.accountId,
                            conversation.remoteAddress,
                            item.body,
                            conversation.remoteDisplayName
                        )
                        threadState = reduceThreadUiState(
                            threadState,
                            ThreadUiEvent.SendOutcomeReceived(
                                outcome = res.toSendOutcome(),
                                clearDraftOnSuccess = false
                            )
                        )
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
                                val sub = (simLossLatch.chosenLineId ?: conversation.accountId).removePrefix("carrier:").toIntOrNull() ?: -1
                                Thread {
                                    val sent = org.evensteven.phone.sms.CarrierSmsHistoryHolder.sendPicture(
                                        context, sub, conversation.remoteAddress, picked, words,
                                    )
                                    android.os.Handler(android.os.Looper.getMainLooper()).post {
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
                                // Blocked: show plain reason, keep draft, no send attempt
                                val block = gate as Blocked
                                simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnBlocked(block))
                                threadState = reduceThreadUiState(
                                    threadState,
                                    ThreadUiEvent.SendFailed(block.plain(context))
                                )
                            }
                            null -> Unit
                        }
                    }
                }
                androidx.compose.material3.TextButton(
                    onClick = {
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
                val pick = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
                ) { picked ->
                    if (picked != null) {
                        val words = effectiveState.draftForSendOrNull().orEmpty()
                        scope.launch {
                            val picture = withContext(Dispatchers.IO) { readPictureForSending(context, picked) }
                            val res = app.callCoordinator.sendPictures(
                                conversation.accountId, conversation.remoteAddress, words,
                                conversation.remoteDisplayName, listOfNotNull(picture),
                            )
                            threadState = reduceThreadUiState(
                                threadState,
                                ThreadUiEvent.SendOutcomeReceived(outcome = res.toSendOutcome(), clearDraftOnSuccess = true),
                            )
                        }
                    }
                }
                androidx.compose.material3.TextButton(
                    onClick = {
                        pick.launch(
                            androidx.activity.result.PickVisualMediaRequest(
                                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    },
                    modifier = Modifier.testTag("line_messages_add_picture"),
                ) { androidx.compose.material3.Text(stringResource(R.string.messages_mms_add_picture)) }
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
            val composerState = if (isSimLossBlocked) {
                effectiveState.copy(
                    isOnline = false,
                    sendError = simLossLatch.reason?.plain(context)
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
                            when (sendGate) {
                                is Sendable -> {
                                    if (isCarrier && !isBlockedThread) {
                                        // Carrier send runs off-thread; the REAL result arrives on
                                        // onResult and decides draft clearing + plain words (Refs #41).
                                        val sendAccountId = simLossLatch.chosenLineId ?: conversation.accountId
                                        carrierSend(
                                            sendAccountId,
                                            conversation.remoteAddress,
                                            text,
                                            conversation.remoteDisplayName
                                        ) { res ->
                                            val success = res is VoipMessageSendResult.Dispatched
                                            simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnSendDispatched(success))
                                            applyCarrierResult(res)
                                            if (success) simLossLatch = simLossLatch.copy(chosenLineId = null)
                                        }
                                    } else {
                                        val res = onSend(
                                            conversation.accountId,
                                            conversation.remoteAddress,
                                            text,
                                            conversation.remoteDisplayName
                                        )
                                        threadState = reduceThreadUiState(
                                            threadState,
                                            ThreadUiEvent.SendOutcomeReceived(
                                                outcome = res.toSendOutcome(),
                                                clearDraftOnSuccess = true
                                            )
                                        )
                                    }
                                }
                                is Blocked -> {
                                    // Blocked: show error, keep draft, do not attempt send
                                    val block = sendGate as Blocked
                                    simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnBlocked(block))
                                    threadState = reduceThreadUiState(
                                        threadState,
                                        ThreadUiEvent.SendFailed(block.plain(context))
                                    )
                                }
                                null -> {
                                    // Not a carrier thread or blocked thread: normal send
                                    val res = onSend(
                                        conversation.accountId,
                                        conversation.remoteAddress,
                                        text,
                                        conversation.remoteDisplayName
                                    )
                                    threadState = reduceThreadUiState(
                                        threadState,
                                        ThreadUiEvent.SendOutcomeReceived(
                                            outcome = res.toSendOutcome(),
                                            clearDraftOnSuccess = true
                                        )
                                    )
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
    onSend: (accountId: String, target: String, body: String) -> VoipMessageSendResult,
    carrierSend: (accountId: String, target: String, body: String, onResult: (VoipMessageSendResult) -> Unit) -> Unit = { _, _, _, onResult ->
        onResult(VoipMessageSendResult.Failed("carrier_send_unavailable"))
    },
    onDismiss: () -> Unit,
    store: ComposerSimLossStore = PrefsComposerSimLossStore(LocalContext.current)
) {
    val defaultId = remember(sipAccounts, sipStatuses) { defaultAccountId(sipAccounts, sipStatuses) }

    fun seedDialogUiState(): NewMessageUiState {
        val base = initialNewMessageUiState(sipAccounts, sipStatuses, initialTarget)
        val record = store.dialogRecord() ?: return base
        return base.copy(
            target = record.target.ifEmpty { base.target },
            body = record.body,
        )
    }

    var uiState by rememberSaveable(
        stateSaver = Saver(
            save = { it.encodeNewMessageUiSaveable() },
            restore = { decodeNewMessageUiSaveable(it) ?: seedDialogUiState() }
        )
    ) {
        mutableStateOf(seedDialogUiState())
    }
    // Original: target was remember(initialTarget) — reset on change, other fields kept.
    // Blank initialTarget never clobbers a restart-restored recipient (Refs #41 persistence leg).
    LaunchedEffect(initialTarget) {
        if (initialTarget.isNotBlank()) {
            uiState = uiState.copy(target = initialTarget)
        }
    }
    // Original: selected account was remember(defaultAccountId) — reset when the
    // default changes, target/body/error kept. A carrier line the user chose is
    // never auto-reset to the SIP default (Refs #41: no silent re-target).
    LaunchedEffect(defaultId) {
        if (uiState.selectedAccountId != defaultId && !uiState.selectedAccountId.startsWith("carrier:")) {
            uiState = uiState.copy(
                selectedAccountId = defaultId,
                selectedRegistration = accountRegistrationKind(sipStatuses, defaultId)
            )
        }
    }

    // Filter carrierOptions to only include currently available SIMs (Refs #41)
    // Gone SIM chips must not remain sendable.
    val filteredCarrierOptions = remember(carrierOptions, simInventory) {
        val availableSubIds = simInventory.bindings
            .mapNotNull { it.subscriptionId?.takeIf { it >= 0 } }
            .toSet()
        carrierOptions.filter { opt ->
            opt.id.startsWith("carrier:") && opt.id.removePrefix("carrier:").toIntOrNull()?.let { it in availableSubIds } == true
                || !opt.id.startsWith("carrier:") // SIP options pass through
        }
    }

    // Sim-loss gate for new message dialog (Refs #41)
    // Gate helper declared before the latch so restore re-derivation can call
    // it (it reads only uiState/simInventory, never the latch itself).
    val dialogContext = LocalContext.current
    fun computeNewMessageGate(): SimLossGate? {
        val accountId = uiState.selectedAccountId
        if (!accountId.startsWith("carrier:")) return null
        val chosenSubId = accountId.removePrefix("carrier:").toIntOrNull() ?: return null
        return simLossGateFor(chosenSubId, dialogContext, simInventory)
    }

    var simLossLatch by rememberSaveable(
        stateSaver = Saver(
            save = { it.encodeSaveable() },
            restore = {
                // Re-derive on restore exactly like the thread sheet: never
                // stale block flags, only the last explicit line choice plus
                // the current gate (Refs #41 persistence leg). The persisted
                // store record wins over the Bundle so a dismissed dialog can
                // never resurrect a stale choice.
                simLossLatchRestored(store.dialogRecord()?.chosenLineId, computeNewMessageGate())
            }
        )
    ) {
        mutableStateOf(SimLossLatch(chosenLineId = store.dialogRecord()?.chosenLineId))
    }
    var showLinePicker by rememberSaveable { mutableStateOf(false) }

    // Persist the dialog draft write-through (Refs #41 persistence leg).
    LaunchedEffect(uiState.target, uiState.body, simLossLatch.chosenLineId) {
        store.saveDialogRecord(
            DialogDraftRecord(
                target = uiState.target,
                body = uiState.body,
                chosenLineId = simLossLatch.chosenLineId,
            )
        )
    }

    // Registration resolved fresh each composition, as the original derived it.
    // Carrier (SIM) options have no SIP registration: the role gate at send
    // time is authoritative, so they present as REGISTERED for canSend.
    val effectiveState = uiState.copy(
        selectedRegistration = if (uiState.selectedAccountId.startsWith("carrier:")) {
            RegistrationKind.REGISTERED
        } else {
            accountRegistrationKind(sipStatuses, uiState.selectedAccountId)
        }
    )
    val accountOptions = remember(sipAccounts, sipStatuses, uiState.selectedAccountId, filteredCarrierOptions) {
        sipAccounts.toEnabledAccountOptions(sipStatuses, selectedAccountId = uiState.selectedAccountId) +
            filteredCarrierOptions.map { it.copy(isSelected = it.id == uiState.selectedAccountId) }
    }

    val selectedRegState = sipStatuses[effectiveState.selectedAccountId]?.state
        ?: RegistrationState.UNREGISTERED
    val selectedLabel = accountOptions.firstOrNull { it.id == effectiveState.selectedAccountId }?.label
        ?: "SIP"
    val offlineWarning = stringResource(
        R.string.route_err_sip_offline,
        selectedLabel,
        stringResource(registrationStateLabelRes(selectedRegState.labelKey))
    )

    // Compute gate for current selection
    val gate = computeNewMessageGate()
    val isSimLossBlocked = gate is Blocked

    // Dismiss clears the persisted dialog draft so a reopened dialog starts fresh.
    val dismissWithClear = {
        store.saveDialogRecord(null)
        onDismiss()
    }

    // Update latch when gate changes to blocked
    LaunchedEffect(gate) {
        if (gate is Blocked) {
            val block = gate as Blocked
            simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnBlocked(block))
        }
    }

    // Effective state for dialog: if sim-loss blocked, treat as not REGISTERED for send gating
    val dialogState = if (isSimLossBlocked) {
        val block = gate as Blocked
        effectiveState.copy(
            selectedRegistration = RegistrationKind.UNREGISTERED,
            errorText = simLossLatch.reason?.plain(LocalContext.current) ?: block.plain(LocalContext.current)
        )
    } else {
        effectiveState
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
    ) {
        NewMessageDialogUi(
            state = dialogState,
            accountOptions = accountOptions,
            offlineWarningText = if (dialogState.showOfflineWarning) offlineWarning else null,
            onEvent = { event ->
                uiState = reduceNewMessageUiState(uiState, event)
                if (isSimLossBlocked && event is NewMessageUiEvent.AccountSelected) {
                    // User changed chip selection: clear the latch but don't auto-send (Refs #41)
                    simLossLatch = reduceSimLossLatch(
                        simLossLatch,
                        SimLossLatchEvent.OnLineChosen(event.accountId)
                    )
                }
            },
            onSendClick = {
                val payload = dialogState.sendPayloadOrNull()
                if (payload != null) {
                    val sendGate = computeNewMessageGate()
                    when (sendGate) {
                        is Sendable -> {
                            if (payload.accountId.startsWith("carrier:")) {
                                // Carrier send runs off-thread; the REAL result decides dismiss
                                // and plain words (Refs #41).
                                carrierSend(payload.accountId, payload.target, payload.body) { res ->
                                    simLossLatch = reduceSimLossLatch(
                                        simLossLatch,
                                        SimLossLatchEvent.OnSendDispatched(res is VoipMessageSendResult.Dispatched)
                                    )
                                    when (res) {
                                        is VoipMessageSendResult.Dispatched -> dismissWithClear()
                                        is VoipMessageSendResult.Failed -> {
                                            val labelSub = payload.accountId.removePrefix("carrier:").toIntOrNull()
                                            val label = labelSub?.let { sub ->
                                                simInventory.bindings.firstOrNull { it.subscriptionId == sub }?.descriptor?.effectiveLabel
                                            }
                                            val plain = mapCategory(res.reason, label)?.plain(dialogContext)
                                            uiState = reduceNewMessageUiState(
                                                uiState,
                                                NewMessageUiEvent.SendFailed(plain ?: res.reason)
                                            )
                                        }
                                    }
                                }
                            } else {
                                when (val res = onSend(payload.accountId, payload.target, payload.body)) {
                                    is VoipMessageSendResult.Dispatched -> {
                                        simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnSendDispatched(true))
                                        dismissWithClear()
                                    }
                                    is VoipMessageSendResult.Failed -> {
                                        simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnSendDispatched(false))
                                        uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendFailed(res.reason))
                                    }
                                }
                            }
                        }
                        is Blocked -> {
                            // Blocked: show plain reason, keep draft, do not attempt send
                            val block = sendGate as Blocked
                            simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnBlocked(block))
                            uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendFailed(block.plain(dialogContext)))
                        }
                        null -> {
                            if (simLossLatch.blocked) {
                                // A sim-loss block must not fall through to another line (Refs #41)
                                val reason = simLossLatch.reason?.plain(dialogContext)
                                    ?: dialogContext.getString(R.string.messages_sim_unavailable, dialogContext.getString(R.string.sim_badge))
                                uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendFailed(reason))
                            } else {
                                // SIP path: normal send
                                when (val res = onSend(payload.accountId, payload.target, payload.body)) {
                                    is VoipMessageSendResult.Dispatched -> dismissWithClear()
                                    is VoipMessageSendResult.Failed ->
                                        uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendFailed(res.reason))
                                }
                            }
                        }
                    }
                }
            },
            onDismiss = dismissWithClear
        )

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
                            // Select the new chip programmatically
                            uiState = uiState.copy(selectedAccountId = "carrier:$newSubId")
                            simLossLatch = reduceSimLossLatch(simLossLatch, SimLossLatchEvent.OnLineChosen("carrier:$newSubId"))
                        }
                    }
                    else -> Unit
                }
            },
            onDismiss = { showLinePicker = false }
        )
    }
}
