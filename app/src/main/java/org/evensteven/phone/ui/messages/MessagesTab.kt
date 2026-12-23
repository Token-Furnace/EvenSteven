package org.evensteven.phone.ui.messages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
import org.evensteven.phone.service.SipCallGuards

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
    /** The outcome may come later; `onResult` answers false when this thread is no longer shown. */
    onSend: (
        accountId: String, target: String, body: String, displayName: String,
        onResult: (VoipMessageSendResult) -> Boolean,
    ) -> Unit,
    onCallPeer: (accountId: String, target: String, displayName: String) -> Unit,
    onDeleteMessage: (messageId: String) -> Unit,
    onDeleteThread: () -> Unit,
    onActiveThreadChanged: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val app = org.evensteven.phone.EvenStevenApp.instance
    val withCounterJoinOffer = rememberCounterJoinOffer(app)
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
    // The typed reply must survive rotation and other activity recreation.
    var savedDraft by rememberSaveable(conversation.threadKey) { mutableStateOf("") }
    var threadState by remember(conversation.threadKey) {
        mutableStateOf(ThreadUiState(isOnline = online, draft = savedDraft))
    }
    LaunchedEffect(online) {
        threadState = reduceThreadUiState(threadState, ThreadUiEvent.IsOnlineChanged(online))
    }
    // Render with the freshly computed availability (same value the effect stores).
    val effectiveState = threadState.copy(
        isOnline = online,
        peer = conversation.remoteAddress,
        line = if (isCarrier) null else app.providerMessages.lineOf(conversation.accountId)
    )

    SideEffect { savedDraft = threadState.draft }
    // Counter-join receive presentation (#747): SIP threads render the joiner
    // presentation of the stored rows (joined set -> one bubble at piece 1,
    // incomplete sets keep every piece with its counter); carrier/MMS/blocked
    // threads keep the plain row mapping untouched. Participation is filtered
    // per row (incoming SIP_SIMPLE only), so mixed threads keep every
    // provider-route row as an individual bubble in order.
    val messageItems = remember(messages, conversation, isCarrier, isBlockedThread) {
        if (!isCarrier && !isBlockedThread && !conversation.threadKey.startsWith("mms:")) {
            messages.toJoinPresentedItems()
        } else {
            messages.toMessageItems()
        }
    }

    val shown = remember(conversation.threadKey) { java.util.concurrent.atomic.AtomicBoolean(true) }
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
                    }
                    // #747: the row of a long text holds the whole text, so a
                    // retry always resends all pieces, never one of them.
                    onSend(
                        conversation.accountId,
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
                                ThreadUiEvent.SendSettled(item.body, res.toSendOutcome())
                            }
                        )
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
                        val words = effectiveState.draftForSendOrNull().orEmpty()
                        val sub = conversation.accountId.removePrefix("carrier:").toIntOrNull() ?: -1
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
                            threadState = reduceThreadUiState(threadState, ThreadUiEvent.PictureChanged(false))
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
            }

            MessageComposer(
                state = effectiveState,
                onDraftChanged = { text ->
                    threadState = reduceThreadUiState(threadState, ThreadUiEvent.DraftChanged(text))
                },
                onSend = {
                    val text = effectiveState.draftForSendOrNull()
                    if (text != null) {
                        withCounterJoinOffer(conversation.accountId, conversation.remoteAddress, text) { chosen ->
                            threadState = reduceThreadUiState(threadState, ThreadUiEvent.SendStarted)
                            onSend(
                                conversation.accountId,
                                conversation.remoteAddress,
                                chosen,
                                conversation.remoteDisplayName
                            ) { res ->
                                threadState = reduceThreadUiState(
                                    threadState,
                                    ThreadUiEvent.SendSettled(text, res.toSendOutcome())
                                )
                                shown.get()
                            }
                        }
                    }
                }
            )
            }
        }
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
    initialTarget: String = "",
    carrierOptions: List<AccountOptionUi> = emptyList(),
    lastUsedSenderId: String? = null,
    onSenderUsed: (senderId: String) -> Unit = {},
    /** The outcome may come later; `onResult` answers false when this dialog is no longer shown. */
    onSend: (accountId: String, target: String, body: String, onResult: (VoipMessageSendResult) -> Boolean) -> Unit,
    onOpenThread: (accountId: String, target: String, threadKey: String) -> Unit,
    onDismiss: () -> Unit
) {
    val withCounterJoinOffer = rememberCounterJoinOffer(org.evensteven.phone.EvenStevenApp.instance)
    // Carrier (SIM) options have no SIP registration: the role gate at send
    // time is authoritative, so they present as REGISTERED for canSend.
    val senderOptions = remember(sipAccounts, sipStatuses, carrierOptions) {
        sipAccounts.toEnabledAccountOptions(sipStatuses) + carrierOptions
    }
    val senderId = composerSenderId(
        lastUsedId = lastUsedSenderId,
        options = senderOptions,
        defaultId = defaultAccountId(sipAccounts, sipStatuses)
    )

    // Recipient, text and chosen sender survive activity recreation.
    var savedTarget by rememberSaveable { mutableStateOf(initialTarget) }
    var savedBody by rememberSaveable { mutableStateOf("") }
    var savedAccountId by rememberSaveable { mutableStateOf<String?>(null) }
    var appliedTarget by rememberSaveable { mutableStateOf(initialTarget) }
    // A started draft keeps its sender (#820), also after recreation.
    var savedDraftStarted by rememberSaveable { mutableStateOf(false) }
    // The reason too: without "not confirmed" the user could send a second copy unwarned.
    var savedErrorText by rememberSaveable { mutableStateOf<String?>(null) }
    // So does the send on its way: this screen may be recreated before its outcome.
    var sendToken by rememberSaveable { mutableStateOf<String?>(null) }
    val notConfirmed = stringResource(R.string.msg_status_not_confirmed)
    var uiState by remember {
        val fresh = initialNewMessageUiState(sipAccounts, sipStatuses, savedTarget)
        val restored = fresh.copy(
            body = savedBody,
            selectedAccountId = savedAccountId ?: fresh.selectedAccountId,
            draftStarted = savedDraftStarted,
            errorText = savedErrorText,
            sending = sendToken != null
        )
        mutableStateOf(withComposerSender(restored, senderId))
    }
    SideEffect {
        savedTarget = uiState.target
        savedBody = uiState.body
        savedAccountId = uiState.selectedAccountId
        savedDraftStarted = uiState.draftStarted
        savedErrorText = uiState.errorText
    }
    val onSent: (NewMessageSendPayload, VoipMessageSendResult) -> Boolean = { payload, res ->
        sendToken = null
        when (res) {
            is VoipMessageSendResult.Dispatched -> {
                onOpenThread(payload.accountId, payload.target, res.threadKey)
                onDismiss()
                true
            }
            is VoipMessageSendResult.Failed -> if (res.mayHaveLeft) {
                // Staying open would invite a second copy; the thread shows the text as not confirmed.
                if (res.storedInThread) onOpenThread(payload.accountId, payload.target, "")
                onDismiss()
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
    // Original: target was remember(initialTarget) — reset on change, other fields kept.
    LaunchedEffect(initialTarget) {
        if (initialTarget != appliedTarget) {
            appliedTarget = initialTarget
            uiState = uiState.copy(target = initialTarget)
        }
    }
    LaunchedEffect(senderId) {
        uiState = withComposerSender(uiState, senderId)
    }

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

    NewMessageDialogUi(
        state = effectiveState,
        accountOptions = accountOptions,
        offlineWarningText = if (effectiveState.showOfflineWarning) offlineWarning else null,
        onEvent = { event ->
            uiState = reduceNewMessageUiState(uiState, event)
            if (event is NewMessageUiEvent.AccountSelected) onSenderUsed(event.accountId)
        },
        onSendClick = {
            val payload = effectiveState.sendPayloadOrNull()
            if (payload != null) {
                withCounterJoinOffer(payload.accountId, payload.target, payload.body) { chosen ->
                    uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendStarted)
                    val token = NewMessageSends.shared.begin(payload.copy(body = chosen), onSent)
                    sendToken = token
                    onSend(payload.accountId, payload.target, chosen) { res ->
                        // Also when the dialog was closed meanwhile: the text left from this line (#820).
                        if (res is VoipMessageSendResult.Dispatched) onSenderUsed(payload.accountId)
                        NewMessageSends.shared.settle(token, res)
                    }
                }
            }
        },
        onDismiss = {
            sendToken?.let(NewMessageSends.shared::forget)
            onDismiss()
        }
    )
}
