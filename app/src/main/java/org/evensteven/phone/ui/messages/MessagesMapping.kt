package org.evensteven.phone.ui.messages

import org.evensteven.counterjoin.JoinItem
import org.evensteven.counterjoin.JoinRow
import org.evensteven.counterjoin.JoinedSet
import org.evensteven.counterjoin.joinPresentation
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.messaging.TextPeer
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
    VoipMessageStatus.REJECTED -> MessageStatusKind.REJECTED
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

/**
 * An untouched composer prefers a registered SIP line, then one that is
 * registering, then an available SIM. If neither transport is available,
 * retain the existing enabled-SIP fallback and its offline warning.
 */
fun composerDefaultSenderId(
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>,
    options: List<AccountOptionUi>
): String {
    val enabled = enabledSipAccounts(sipAccounts)
    val registered = enabled.firstOrNull { sipStatuses[it.id]?.state == RegistrationState.REGISTERED }
    val registering = enabled.firstOrNull { sipStatuses[it.id]?.state == RegistrationState.REGISTERING }
    val simOption = options.firstOrNull { it.id.startsWith("carrier:") }
    return registered?.id ?: registering?.id ?: simOption?.id ?: enabled.firstOrNull()?.id.orEmpty()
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
    registrationKind: RegistrationKind,
    seenLastMessageIdByThread: Map<String, String> = emptyMap(),
    contactOf: (String) -> String? = { null },
): ThreadListItemUi = TextPeer.of(contactOf, this).let { peer -> ThreadListItemUi(
    threadKey = threadKey,
    accountId = accountId,
    remoteAddress = remoteAddress,
    remoteDisplayName = remoteDisplayName,
    title = peer.title ?: remoteDisplayName,
    sentName = peer.sentName,
    preview = previewFor(contactOf),
    initial = initialFor(peer.title ?: remoteDisplayName),
    unreadCount = unreadCount,
    timestampMs = lastTimestampMs,
    accountLabel = accountLabelOrFallback(accountLabel),
    registrationKind = registrationKind,
    // Null only for stub conversations with no row behind them (MMS registry
    // stubs), whose ordering identity is the threadKey itself (see model).
    lastMessageId = lastMessageId?.takeIf { it.isNotEmpty() } ?: threadKey,
    readState = threadReadState(
        unreadCount = unreadCount,
        threadKey = threadKey,
        lastMessageId = lastMessageId?.takeIf { it.isNotEmpty() } ?: threadKey,
        seenLastMessageIdByThread = seenLastMessageIdByThread,
    ),
    sendMark = sendMark(),
    // #1114: a blank preview on a plain SIP thread is a text-less arrival
    // stored as a placeholder row, never a picture message.
    previewIsCannotShow = lastMessagePreview.isBlank() &&
        transport == org.evensteven.phone.model.VoipMessageTransport.SIP_SIMPLE
) }

private fun VoipConversation.sendMark(): SendMark? {
    if (transport == VoipMessageTransport.CARRIER_SMS) return null
    val send = unresolvedSend()
    if (send == null && lastMessageDirection != VoipMessageDirection.OUTGOING) return null
    val id = send?.id ?: lastMessageId ?: return null
    val status = presentedStatus(
        send?.status ?: lastMessageStatus,
        VoipMessageDirection.OUTGOING,
        send?.transport ?: transport,
    )
    return when (status) {
        MessageStatusKind.FAILED, MessageStatusKind.REJECTED, MessageStatusKind.UNKNOWN -> SendMark(id, status)
        else -> null
    }
}

/** Group and blocked-folder previews name a member; they read as the saved name too. */
private fun VoipConversation.previewFor(contactOf: (String) -> String?): String {
    if (threadKey != CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY) {
        return TextPeer.groupBody(contactOf, remoteAddress, lastMessagePreview)
    }
    val name = contactOf(remoteAddress) ?: return lastMessagePreview
    if (!lastMessagePreview.startsWith(remoteAddress)) return lastMessagePreview
    return name + lastMessagePreview.substring(remoteAddress.length)
}

/**
 * Whole-list mapping with the original lookups applied per row:
 * label `accountLabels[accountId] ?: "SIP"`, kind missing-status UNREGISTERED.
 */
fun List<VoipConversation>.toThreadListItems(
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>,
    carrierAccountLabel: String? = null,
    seenLastMessageIdByThread: Map<String, String> = emptyMap(),
    contactOf: (String) -> String? = { null },
): List<ThreadListItemUi> {
    val accountLabels = sipAccounts.toAccountLabels()
    return map { conversation ->
        conversation.toThreadListItemUi(
            seenLastMessageIdByThread = seenLastMessageIdByThread,
            contactOf = contactOf,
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
    status = presentedStatus(status, direction, transport),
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
 * that is the transport truth - but neither the bubble nor the list may claim more than
 * "not confirmed": [MessageStatusKind.UNKNOWN] renders the neutral
 * "Not confirmed" state, is never retryable (the message may already have
 * reached the server), and is localized in every shipped locale.
 */
private fun presentedStatus(
    status: VoipMessageStatus,
    direction: VoipMessageDirection,
    transport: VoipMessageTransport,
): MessageStatusKind {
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
    val lostParts = lostPartPlaceholderFlags()
    return mapIndexed { index, message ->
        message.toMessageItemUi(stableKey = stableKeys[index])
            .copy(lostPartPlaceholder = lostParts[index])
    }
}

/**
 * #1145 signature 1 flags, index-aligned with this list: true for a blank
 * plain-SIP row that sits in the burst of readable incoming text. Both the
 * plain row mapping and the joiner presentation read the same flags, so the
 * lost-part notice surfaces identically on every thread kind.
 */
internal fun List<VoipMessage>.lostPartPlaceholderFlags(): List<Boolean> =
    mapIndexed { index, message ->
        val previous = getOrNull(index - 1)
        previous != null && message.isLostPartPlaceholderAfter(previous)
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
        // #1114: a picture or file is not a lost piece of the text before it.
        ":${org.evensteven.phone.sip.SipIncomingMessagePolicy.NON_TEXT_ID_PREFIX}" !in id &&
        transport == org.evensteven.phone.model.VoipMessageTransport.SIP_SIMPLE &&
        direction == org.evensteven.phone.model.VoipMessageDirection.INCOMING &&
        previous.body.isNotBlank() &&
        previous.direction == org.evensteven.phone.model.VoipMessageDirection.INCOMING &&
        previous.transport == org.evensteven.phone.model.VoipMessageTransport.SIP_SIMPLE &&
        timestampMs - previous.timestampMs in 0..LOST_PART_BURST_MS

// ---------------------------------------------------------------------------
// Counter-join receive presentation (#747): stored rows -> joiner presentation
// ---------------------------------------------------------------------------

/**
 * Joiner row for a stored message. Only incoming SIP_SIMPLE rows participate
 * in joining (spec: plain SIP MESSAGE line only, never the token/provider
 * route); every other row is carried through [JoinRow.incoming] == false so
 * it never opens or joins a set but keeps its individual bubble in order.
 */
fun VoipMessage.toJoinRow(): JoinRow = JoinRow(
    id = id,
    sender = remoteAddress,
    line = accountId,
    body = body,
    timestampMs = timestampMs,
    incoming = direction == VoipMessageDirection.INCOMING && transport == VoipMessageTransport.SIP_SIMPLE,
)

fun List<VoipMessage>.toJoinRows(): List<JoinRow> = map { it.toJoinRow() }

/** Synthetic bubble id for a joined set: `join:` + the piece row ids in n order. */
fun joinBubbleId(pieceRowIds: List<String>): String =
    JOIN_BUBBLE_ID_PREFIX + pieceRowIds.joinToString(JOIN_PIECE_ID_DELIMITER)

/**
 * The stored row ids a delete acts on: the piece rows for a joined bubble,
 * the raw id itself for every normal bubble.
 */
fun resolveDeleteMessageIds(id: String): List<String> =
    if (id.startsWith(JOIN_BUBBLE_ID_PREFIX)) {
        id.removePrefix(JOIN_BUBBLE_ID_PREFIX)
            .split(JOIN_PIECE_ID_DELIMITER)
            .filter { it.isNotEmpty() }
    } else {
        listOf(id)
    }

/** How far the change from pieces to one text has come on screen (#747). */
enum class JoinStage {
    /** The last piece has just arrived; every piece is where it arrived. */
    AS_RECEIVED,

    /** The pieces stand together in the order 1..m. */
    ORDERED,

    /** One bubble, still growing to its full size. */
    JOINED,
}

/**
 * Receive presentation of a thread's stored rows: [joinPresentation] over the
 * rows, mapped to bubbles. A completed joined set replaces its piece bubbles
 * by one bubble (text = set text, timestamp = piece 1); incomplete sets leave
 * every piece as an individual bubble with its counter visible. Piece rows
 * stay stored; the join is a presentation of stored rows, reversible.
 *
 * [stages] holds the sets, by bubble id, that are changing on screen now. The
 * joined bubble keeps the list key of piece 1, so that this bubble grows into
 * the whole text while the others go away.
 */
fun List<VoipMessage>.toJoinPresentedItems(stages: Map<String, JoinStage> = emptyMap()): List<MessageItemUi> {
    val sets = joinPresentation(toJoinRows()).filterIsInstance<JoinItem.Joined>().map { it.set }
        .filter { stages[joinBubbleId(it.pieceRowIds)] != JoinStage.AS_RECEIVED }
    val setByFirstPiece = sets.associateBy { it.pieceRowIds.first() }
    val otherPieces = sets.flatMapTo(HashSet()) { it.pieceRowIds.drop(1) }
    val rowById = associateBy { it.id }
    // #1145 signature 1: the same flags as the plain row mapping, so a blank
    // plain-SIP row in the burst of readable incoming text says part was lost
    // on the SIP (joiner) presentation too.
    val lostParts = lostPartPlaceholderFlags()
    val lostPartById = buildMap {
        forEachIndexed { index, message -> putIfAbsent(message.id, lostParts[index]) }
    }
    // Bubbles keep the stored (insertion) order of #609: joinPresentation sorts
    // by wall clock for its time window, which must not reorder the thread.
    val bubbles = mapIndexedNotNull { index, row ->
        if (row.id in otherPieces) null else index to row
    }.flatMap { (index, row) ->
        val set = setByFirstPiece[row.id]
        when {
            set == null -> listOf(
                row.id to row.toMessageItemUi(stableKey = "")
                    .copy(lostPartPlaceholder = lostParts[index])
            )
            stages[joinBubbleId(set.pieceRowIds)] == JoinStage.ORDERED ->
                set.pieceRowIds.mapNotNull { rowById[it] }.map {
                    it.id to it.toMessageItemUi(stableKey = "")
                        .copy(lostPartPlaceholder = lostPartById[it.id] ?: false)
                }
            else -> listOf(row.id to joinedMessageItemUi(set, this))
        }
    }
    val stableKeys = stableMessageKeys(bubbles.map { it.first })
    return bubbles.mapIndexed { i, (_, bubble) -> bubble.copy(stableKey = stableKeys[i]) }
}

/** The stored pieces behind a joined bubble, as they arrived; empty for every other bubble. */
fun List<VoipMessage>.originalPiecesOf(item: MessageItemUi): List<MessageItemUi> {
    if (!item.id.startsWith(JOIN_BUBBLE_ID_PREFIX)) return emptyList()
    val ids = resolveDeleteMessageIds(item.id).toSet()
    return filter { it.id in ids }.toMessageItems()
}

private fun joinedMessageItemUi(set: JoinedSet, rows: List<VoipMessage>): MessageItemUi {
    val firstPiece = rows.firstOrNull { it.id == set.pieceRowIds.firstOrNull() }
    return MessageItemUi(
        stableKey = "",
        id = joinBubbleId(set.pieceRowIds),
        accountId = firstPiece?.accountId ?: "",
        remoteAddress = firstPiece?.remoteAddress ?: "",
        body = set.text,
        isOutgoing = false,
        status = MessageStatusKind.RECEIVED,
        errorDetail = "",
        timestampMs = set.timestampMs,
    )
}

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
 * "HH:mm" or "h:mm a" in the default locale/timezone: the time part follows
 * the phone's own 24-hour setting ([is24HourFormat], which the caller reads
 * with DateFormat.is24HourFormat(context)); when it is true the result is
 * identical to the original private formatter. Kept here so the composable
 * need not re-implement it; result is timezone/locale dependent by design
 * (pass [locale] to pin the locale only).
 */
fun formatMessageTime(
    timestampMs: Long,
    locale: Locale = Locale.getDefault(),
    is24HourFormat: Boolean = true,
): String =
    if (is24HourFormat) SimpleDateFormat("HH:mm", locale).format(Date(timestampMs))
    else SimpleDateFormat("h:mm a", locale).format(Date(timestampMs))

/** Synthetic bubble id prefix for a joined counter-join set. */
const val JOIN_BUBBLE_ID_PREFIX = "join:"

/** Separator inside a joined bubble id: the piece row ids in n order. */
const val JOIN_PIECE_ID_DELIMITER = ","
