package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Conversion from the `model.*` / `messaging.*` types to the pure UI types in
 * `MessagesState.kt`. This is the ONLY new Messages file allowed to import those
 * packages; rendering/reducer logic must not.
 *
 * Ordering contract: every list mapping preserves input order verbatim
 * (`map`/`filter` only — no sorting), matching the original LazyColumns.
 * Equal timestamps and duplicate messages/ids are therefore kept as given.
 */

fun RegistrationState.toRegistrationKind(): RegistrationKind = when (this) {
    RegistrationState.UNREGISTERED -> RegistrationKind.UNREGISTERED
    RegistrationState.REGISTERING -> RegistrationKind.REGISTERING
    RegistrationState.REGISTERED -> RegistrationKind.REGISTERED
    RegistrationState.ERROR -> RegistrationKind.ERROR
}

fun VoipMessageStatus.toMessageStatusKind(): MessageStatusKind = when (this) {
    VoipMessageStatus.QUEUED -> MessageStatusKind.QUEUED
    VoipMessageStatus.SENDING -> MessageStatusKind.SENDING
    VoipMessageStatus.SENT -> MessageStatusKind.SENT
    VoipMessageStatus.DELIVERED -> MessageStatusKind.DELIVERED
    VoipMessageStatus.FAILED -> MessageStatusKind.FAILED
    VoipMessageStatus.RECEIVED -> MessageStatusKind.RECEIVED
    VoipMessageStatus.UNKNOWN -> MessageStatusKind.UNKNOWN
}

/** Registration kind for [accountId]; missing status means UNREGISTERED (original `?:`). */
fun accountRegistrationKind(
    sipStatuses: Map<String, AccountStatus>,
    accountId: String
): RegistrationKind =
    sipStatuses[accountId]?.state?.toRegistrationKind() ?: RegistrationKind.UNREGISTERED

/** `id -> effectiveLabel`, as the original `remember(sipAccounts)` built it (last duplicate id wins). */
fun List<SipAccount>.toAccountLabels(): Map<String, String> =
    associate { it.id to it.effectiveLabel }

/** Enabled accounts only, input order preserved (the dialog's chip list). */
fun enabledSipAccounts(sipAccounts: List<SipAccount>): List<SipAccount> =
    sipAccounts.filter { it.enabled }

fun hasEnabledSipAccount(sipAccounts: List<SipAccount>): Boolean =
    sipAccounts.any { it.enabled }

/**
 * Exact original default: first enabled REGISTERED account, else first enabled,
 * else "". (Overload of the pure primitive version in `MessagesState.kt`.)
 */
fun defaultAccountId(
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>
): String {
    val enabled = enabledSipAccounts(sipAccounts)
    return enabled.firstOrNull { sipStatuses[it.id]?.state == RegistrationState.REGISTERED }?.id
        ?: enabled.firstOrNull()?.id
        ?: ""
}

/** `account != null && account.enabled && state == REGISTERED`, missing status = UNREGISTERED. */
fun isOnline(account: SipAccount?, accountStatus: AccountStatus?): Boolean =
    isOnline(
        accountPresent = account != null,
        accountEnabled = account?.enabled ?: false,
        registrationKind = accountStatus?.state?.toRegistrationKind()
            ?: RegistrationKind.UNREGISTERED
    )

// ---------------------------------------------------------------------------
// Conversations -> thread list items (order preserved, never sorted)
// ---------------------------------------------------------------------------

fun VoipConversation.toThreadListItemUi(
    accountLabel: String?,
    registrationKind: RegistrationKind
): ThreadListItemUi = ThreadListItemUi(
    threadKey = threadKey,
    accountId = accountId,
    remoteAddress = remoteAddress,
    remoteDisplayName = remoteDisplayName,
    title = remoteDisplayName,
    preview = lastMessagePreview,
    initial = initialFor(remoteDisplayName),
    unreadCount = unreadCount,
    timestampMs = lastTimestampMs,
    accountLabel = accountLabelOrFallback(accountLabel),
    registrationKind = registrationKind,
    // #1114: a blank preview on a plain SIP thread is a text-less arrival
    // stored as a placeholder row, never a picture message.
    previewIsCannotShow = lastMessagePreview.isBlank() &&
        transport == org.evensteven.phone.model.VoipMessageTransport.SIP_SIMPLE
)

/**
 * Whole-list mapping with the original lookups applied per row:
 * label `accountLabels[accountId] ?: "SIP"`, kind missing-status UNREGISTERED.
 */
fun List<VoipConversation>.toThreadListItems(
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>,
    carrierAccountLabel: String? = null,
): List<ThreadListItemUi> {
    val accountLabels = sipAccounts.toAccountLabels()
    return map { conversation ->
        conversation.toThreadListItemUi(
            // Carrier threads have no SIP account; label them from the
            // caller-resolved SIM badge instead of the "SIP" fallback.
            accountLabel = accountLabels[conversation.accountId]
                ?: carrierAccountLabel?.takeIf {
                    conversation.transport == org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS
                },
            registrationKind = accountRegistrationKind(sipStatuses, conversation.accountId)
        )
    }
}

// ---------------------------------------------------------------------------
// Messages -> message items (order preserved, duplicates kept, keys unique)
// ---------------------------------------------------------------------------

fun VoipMessage.toMessageItemUi(stableKey: String): MessageItemUi = MessageItemUi(
    stableKey = stableKey,
    id = id,
    accountId = accountId,
    remoteAddress = remoteAddress,
    body = body,
    isOutgoing = direction == VoipMessageDirection.OUTGOING,
    status = presentedStatus(),
    errorDetail = errorDetail,
    timestampMs = timestampMs
)

/**
 * NETLOSS-5 / #532: the user-facing status for one stored message.
 *
 * A SIP MESSAGE carries no delivery receipt: a 2xx final response only
 * proves the SIP server accepted it, and the server's own routing can still
 * fail afterwards (PBX-MSG21 evidence: 202 Accepted, then the message
 * dialplan died and the recipient never got it). The stored row keeps SENT -
 * that is the transport truth - but the bubble must not claim more than
 * "not confirmed": [MessageStatusKind.UNKNOWN] renders the neutral
 * "Not confirmed" state, is never retryable (the message may already have
 * reached the server), and is localized in every shipped locale.
 */
private fun VoipMessage.presentedStatus(): MessageStatusKind {
    val kind = status.toMessageStatusKind()
    return if (direction == VoipMessageDirection.OUTGOING &&
        transport == VoipMessageTransport.SIP_SIMPLE &&
        kind == MessageStatusKind.SENT
    ) {
        MessageStatusKind.UNKNOWN
    } else {
        kind
    }
}

/**
 * Whole-list mapping: input order preserved (equal timestamps/duplicates kept),
 * each item gets a [stableMessageKeys] key so duplicate raw ids cannot crash
 * a LazyColumn keyed on `stableKey`.
 */
fun List<VoipMessage>.toMessageItems(): List<MessageItemUi> {
    val stableKeys = stableMessageKeys(map { it.id })
    return mapIndexed { index, message ->
        val item = message.toMessageItemUi(stableKey = stableKeys[index])
        val previous = getOrNull(index - 1)
        item.copy(
            lostPartPlaceholder = previous != null && message.isLostPartPlaceholderAfter(previous),
        )
    }
}

/** Burst window for the 640-cut signature (#1145): the `SmsCopies` pairing window. */
internal const val LOST_PART_BURST_MS = 10 * 60_000L

/**
 * True when this blank plain-SIP row sits in the burst of a longer text:
 * the immediately preceding row in the thread is readable incoming text
 * stamped at most [LOST_PART_BURST_MS] earlier (thread order is display
 * order). A standalone blank row stays generic.
 */
internal fun VoipMessage.isLostPartPlaceholderAfter(previous: VoipMessage): Boolean =
    body.isBlank() &&
        transport == org.evensteven.phone.model.VoipMessageTransport.SIP_SIMPLE &&
        direction == org.evensteven.phone.model.VoipMessageDirection.INCOMING &&
        previous.body.isNotBlank() &&
        previous.direction == org.evensteven.phone.model.VoipMessageDirection.INCOMING &&
        previous.transport == org.evensteven.phone.model.VoipMessageTransport.SIP_SIMPLE &&
        timestampMs - previous.timestampMs in 0..LOST_PART_BURST_MS

// ---------------------------------------------------------------------------
// Accounts -> dialog options / initial new-message state
// ---------------------------------------------------------------------------

fun SipAccount.toAccountOptionUi(
    registrationKind: RegistrationKind,
    isSelected: Boolean = false
): AccountOptionUi = AccountOptionUi(
    id = id,
    label = effectiveLabel,
    registrationKind = registrationKind,
    isSelected = isSelected
)

/** Enabled accounts only (dialog chips), input order preserved. */
fun List<SipAccount>.toEnabledAccountOptions(
    sipStatuses: Map<String, AccountStatus>,
    selectedAccountId: String? = null
): List<AccountOptionUi> =
    enabledSipAccounts(this).map { account ->
        account.toAccountOptionUi(
            registrationKind = accountRegistrationKind(sipStatuses, account.id),
            isSelected = account.id == selectedAccountId
        )
    }

/**
 * Initial dialog state: selected = [defaultAccountId], its registration kind,
 * target = [initialTarget] (raw, as the original `remember(initialTarget)`).
 */
fun initialNewMessageUiState(
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>,
    initialTarget: String = ""
): NewMessageUiState {
    val selectedAccountId = defaultAccountId(sipAccounts, sipStatuses)
    return NewMessageUiState(
        selectedAccountId = selectedAccountId,
        target = initialTarget,
        selectedRegistration = accountRegistrationKind(sipStatuses, selectedAccountId)
    )
}

/** Converts the gateway result to the pure [SendOutcome] the reducers consume. */
fun VoipMessageSendResult.toSendOutcome(): SendOutcome = when (this) {
    is VoipMessageSendResult.Dispatched ->
        SendOutcome.Dispatched(externalMessageId = externalMessageId, threadKey = threadKey)
    is VoipMessageSendResult.Failed ->
        SendOutcome.Failed(reason = reason, textStaysOut = storedInThread || mayHaveLeft)
}

/**
 * "HH:mm" in the default locale/timezone, identical to the original private
 * formatter. Kept here so the composable need not re-implement it; result is
 * timezone/locale dependent by design (pass [locale] to pin the locale only).
 */
fun formatMessageTime(timestampMs: Long, locale: Locale = Locale.getDefault()): String =
    SimpleDateFormat("HH:mm", locale).format(Date(timestampMs))
