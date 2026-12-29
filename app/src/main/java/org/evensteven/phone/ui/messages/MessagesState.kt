package org.evensteven.phone.ui.messages

import androidx.compose.runtime.Immutable
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.messaging.LineMessaging
import org.evensteven.phone.messaging.ProviderSendAttempts
import org.evensteven.phone.messaging.ProviderSendPolicy
import org.evensteven.phone.messaging.SmsLength
import org.evensteven.phone.messaging.SmsLength.ComposerHint

/**
 * Pure UI state/models/events for the Messages tab.
 *
 * Zero imports from `model.*`, android, or Compose UI; `messaging.*` is used
 * only for the derived `composerHint` counter (SmsLength).
 * Model conversion lives in `MessagesMapping.kt`; this file takes primitives only,
 * so it is unit-testable without Android/repo/SDK types.
 *
 * Ordering contract (preserved from the original composables): lists are rendered
 * in the order they are given. Nothing here sorts by timestamp or key.
 */

/** Android-free mirror of `RegistrationState` (which carries a de-resourced `labelKey`, resolved app-side #20 slice 2). */
enum class RegistrationKind {
    UNREGISTERED,
    REGISTERING,
    REGISTERED,
    ERROR
}

val RegistrationKind.isRegistered: Boolean get() = this == RegistrationKind.REGISTERED

/**
 * Android-free mirror of `VoipMessageStatus`.
 *
 * [UNKNOWN] means the outcome is uncertain: it is never retryable and shows
 * no sent indicator, only the neutral not-confirmed bubble. When a
 * definitive failure detail is recorded alongside it (e.g. a carrier
 * partial failure), that detail is shown as error text under the neutral
 * icon — visible failure, still no resend offer (see [MessageItemUi.visibleErrorDetail]).
 */
enum class MessageStatusKind {
    QUEUED,
    SENDING,
    SENT,
    DELIVERED,
    FAILED,
    REJECTED,
    RECEIVED,
    UNKNOWN
}

/**
 * Pure mirror of `messaging.VoipMessageSendResult`. The mapping file converts the
 * real result to this type; reducers below depend only on this sealed type.
 */
sealed interface SendOutcome {
    data class Dispatched(
        val externalMessageId: String = "",
        val threadKey: String = ""
    ) : SendOutcome

    /**
     * [textStaysOut]: do not put the text back into the composer. Its failed
     * row in the thread offers the retry, or it may already have been sent.
     */
    data class Failed(val reason: String, val textStaysOut: Boolean = false) : SendOutcome
}

/** Reason of a [SendOutcome.Failed], or null when dispatched. */
val SendOutcome.failureReasonOrNull: String?
    get() = (this as? SendOutcome.Failed)?.reason

/**
 * One conversation row. Mirrors the original `LazyColumn` row:
 * key is `threadKey` verbatim (no disambiguation, exactly as before),
 * timestamps stay raw [Long]s (formatting stays in the composable).
 */
/**
 * How much a thread row still needs the user, beyond the unread count:
 * - [NEW]: its latest message arrived after the list was last shown (the
 *   recorded seen last-message id differs, or was never recorded);
 * - [UNREAD]: that same latest message was already seen in the list on a
 *   previous visit, but the conversation was not opened (opening a
 *   conversation clears its unread count, for SIP and SIM alike);
 * - [READ]: nothing unread in the thread.
 *
 * Colour alone never carries this: rows pair it with bold text, the count
 * badge and a visible New/Unread label.
 */
enum class ThreadReadState {
    NEW,
    UNREAD,
    READ
}

@Immutable
data class ThreadListItemUi(
    val threadKey: String,
    val accountId: String,
    val remoteAddress: String,
    val remoteDisplayName: String,
    val title: String,
    val preview: String,
    val initial: String,
    val unreadCount: Int,
    val timestampMs: Long,
    val accountLabel: String,
    val registrationKind: RegistrationKind,
    /** Latest-inserted message id (#609 identity), or "" when not carried. */
    val lastMessageId: String = "",
    /** See [ThreadReadState]; defaults keep older constructions read-neutral. */
    val readState: ThreadReadState = ThreadReadState.READ,
    /** True when the blank preview is a text-less SIP placeholder (#1114), not a picture message. */
    val previewIsCannotShow: Boolean = false,
    /** The name the far end sent, only when it differs from [title] (#1489); drawn labelled. */
    val sentName: String? = null,
    /** Independent of the preview, which can be an incoming text. */
    val sendMark: SendMark? = null,
) {
    /** LazyColumn key — identical to [threadKey], as in the original. */
    val key: String get() = threadKey

    val hasUnread: Boolean get() = unreadCount > 0
    val isRegistered: Boolean get() = registrationKind.isRegistered
}

data class SendMark(
    val messageId: String,
    val status: MessageStatusKind,
)

/**
 * Classifies one thread from its existing unread count (SIP `is_read`
 * rows; SIM provider read flags — never a second read flag) plus the
 * last-message ids recorded as seen in the list at the previous visit.
 */
fun threadReadState(
    unreadCount: Int,
    threadKey: String,
    lastMessageId: String,
    seenLastMessageIdByThread: Map<String, String>,
): ThreadReadState = when {
    unreadCount <= 0 -> ThreadReadState.READ
    lastMessageId.isNotEmpty() && seenLastMessageIdByThread[threadKey] == lastMessageId ->
        ThreadReadState.UNREAD
    else -> ThreadReadState.NEW
}

/** True when no thread has anything unread (vacuously true for an empty list). */
fun List<ThreadListItemUi>.allCaughtUp(): Boolean = none { it.hasUnread }

/** threadKey -> lastMessageId for rows that carry one; the next visit's seen record. */
fun seenSnapshotFor(items: List<ThreadListItemUi>): Map<String, String> =
    items.filter { it.lastMessageId.isNotEmpty() }
        .associate { it.threadKey to it.lastMessageId }

/**
 * One message bubble. [body] and [errorDetail] are raw/untrimmed, exactly as the
 * original (retry re-sends the original body verbatim).
 *
 * [stableKey] is unique within its list even when [id] is duplicated;
 * [id] stays raw because delete/copy act on it.
 * Status indicators reproduce the original outgoing-only gating:
 * incoming messages never show status icons, retry, or error detail.
 */
@Immutable
data class MessageItemUi(
    val stableKey: String,
    val id: String,
    val accountId: String,
    val remoteAddress: String,
    val body: String,
    val isOutgoing: Boolean,
    val status: MessageStatusKind,
    val errorDetail: String,
    val timestampMs: Long,
    /**
     * True for a blank plain-SIP placeholder that follows readable text
     * from the same thread within the burst window (#1145 signature 1,
     * the ~640-char cut): the bubble says part of the text was lost
     * instead of the generic cannot-show wording. Deterministic from
     * list neighbours only; content is never guessed.
     */
    val lostPartPlaceholder: Boolean = false
) {
    /**
     * Error text to render: outgoing + (FAILED or UNKNOWN) + non-blank
     * detail. FAILED keeps its detail next to the retry offer; UNKNOWN
     * shows a recorded definitive-failure detail (e.g. carrier partial
     * failure) next to the neutral not-confirmed icon, without ever
     * becoming retryable — the message may already have reached the peer.
     */
    val visibleErrorDetail: String?
        get() = if (isOutgoing && errorDetail.isNotBlank() &&
            (status == MessageStatusKind.FAILED || status == MessageStatusKind.REJECTED || status == MessageStatusKind.UNKNOWN)
        ) errorDetail else null

    /** Plain-words kind of [visibleErrorDetail] for internal category codes; RAW shows the detail as stored. */
    val visibleErrorDetailKind: ProviderDetailKind
        get() = providerDetailKind(visibleErrorDetail)

    /**
     * Retry is offered only for a definitive FAILED or REJECTED outcome. The retry path
     * resends [body] verbatim over SIP, so an uncertain status
     * ([MessageStatusKind.UNKNOWN] or any non-FAILED/REJECTED value) must never
     * expose it: the message may already have reached the peer. REJECTED means
     * the provider refused it: a resend is a fresh user decision, safe to offer.
     */
    val canRetry: Boolean get() = isOutgoing && (status == MessageStatusKind.FAILED || status == MessageStatusKind.REJECTED)
    val isFailed: Boolean get() = status == MessageStatusKind.FAILED || status == MessageStatusKind.REJECTED

    val showSendingIndicator: Boolean
        get() = isOutgoing &&
            (status == MessageStatusKind.SENDING || status == MessageStatusKind.QUEUED)

    val showSentIndicator: Boolean
        get() = isOutgoing &&
            (status == MessageStatusKind.SENT || status == MessageStatusKind.DELIVERED)

    val showFailedIndicator: Boolean get() = canRetry
}

/**
 * Plain-words kind of a provider failure detail (#1145 signature 4):
 * internal category codes (send_error, no_source, relay refusals) are
 * shown as localized sentences by the bubble; every other detail —
 * including the token port's already-plain sentences — shows as stored.
 */
enum class ProviderDetailKind { SEND_ERROR, NO_SOURCE, RELAY_REFUSED, RELAY_AUTH_REFUSED, PICTURE_NOT_READY, RAW }

fun providerDetailKind(detail: String?): ProviderDetailKind = when (detail) {
    ProviderSendAttempts.SEND_ERROR -> ProviderDetailKind.SEND_ERROR
    ProviderSendAttempts.NO_SOURCE -> ProviderDetailKind.NO_SOURCE
    ProviderSendAttempts.RELAY_REFUSED -> ProviderDetailKind.RELAY_REFUSED
    ProviderSendAttempts.RELAY_AUTH_REFUSED -> ProviderDetailKind.RELAY_AUTH_REFUSED
    ProviderSendAttempts.PICTURE_NOT_READY -> ProviderDetailKind.PICTURE_NOT_READY
    else -> ProviderDetailKind.RAW
}

/** One enabled-account chip in the new-message dialog (enabled only, order preserved). */
@Immutable
data class AccountOptionUi(
    val id: String,
    val label: String,
    val registrationKind: RegistrationKind,
    val isSelected: Boolean = false
) {
    val isRegistered: Boolean get() = registrationKind.isRegistered
}

/**
 * State for the thread sheet: composer draft, send error, long-press action
 * target, and availability.
 *
 * The action target is held by [actionMessageKey] (the unique stable key) plus
 * [actionMessageId] (the raw id delete/copy act on) — never by a whole message
 * object — so two messages sharing an id stay individually addressable.
 */
@Immutable
data class ThreadUiState(
    val draft: String = "",
    val sendError: String? = null,
    val actionMessageId: String? = null,
    val actionMessageKey: String? = null,
    val isOnline: Boolean = false,
    /** The thread's other side: only phone numbers can use the line's provider. */
    val peer: String = "",
    /** The line's provider sources, or null when it has none (also for carrier threads). */
    val line: LineMessaging? = null,
    /** A picture is being picked or sent together with [draft]. */
    val hasPicture: Boolean = false,
    /** Uri of the picture waiting in the composer (#974); it leaves only on Send. */
    val attachedPicture: String? = null,
    /** The attached picture is being sent; Send is off until the result is known. */
    val sendingPicture: Boolean = false
) {
    /** Send needs words, or a picture waiting to leave with them (#974). */
    val canSend: Boolean
        get() = isOnline && !sendingPicture && (draft.isNotBlank() || attachedPicture != null)

    /** Original call-button enablement. */
    val canCall: Boolean get() = isOnline

    /** Body that would be sent: `draft.trim()` (never sent when blank). */
    val trimmedDraft: String get() = draft.trim()

    /**
     * Counter for the composer: what will happen to [trimmedDraft], the text
     * that is really sent. It asks the same [ProviderSendPolicy.choose] as the
     * send itself, so the hint and the send cannot disagree.
     *
     * A line with only the direct token refuses a text over 160 characters
     * without a picture (VoipMsDirectPort); [SmsLength.composerHint] applies
     * that same character limit when the chosen way is the provider, so a
     * text that goes by SIP instead is not flagged for it (#949).
     */
    val composerHint: ComposerHint
        get() {
            val text = trimmedDraft
            val chosen = when {
                line == null -> ProviderSendPolicy.Way.SIP // no provider, or a carrier thread
                else -> ProviderSendPolicy.choose(peer, text, if (hasPicture) listOf(0) else emptyList(), providerReady = true)
            }
            return SmsLength.composerHint(
                text = text,
                hasPicture = hasPicture,
                line = line,
                way = chosen
            )
        }

    /** Non-blank-only view of [sendError], matching the original visibility check. */
    val visibleSendError: String? get() = sendError?.takeIf { it.isNotBlank() }

    val hasActionMessage: Boolean get() = actionMessageKey != null || actionMessageId != null

    /** Trimmed draft to send, or null when it is blank (original early-return). */
    fun draftForSendOrNull(): String? = trimmedDraft.takeIf { it.isNotEmpty() }
}

/**
 * State for the new-message dialog.
 *
 * [selectedRegistration] mirrors the selected account's external registration
 * state; it is updated via [NewMessageUiEvent.RegistrationChanged] /
 * [NewMessageUiEvent.AccountSelected] as statuses change.
 */
@Immutable
data class NewMessageUiState(
    val selectedAccountId: String = "",
    val target: String = "",
    val body: String = "",
    val errorText: String? = null,
    val selectedRegistration: RegistrationKind = RegistrationKind.UNREGISTERED,
    /** True once the user picked a sender or typed: the sender is then theirs (#820). */
    val draftStarted: Boolean = false,
    /** Waiting for the outcome of the text shown: a second press must not send it twice. */
    val sending: Boolean = false,
    /** Uri of the picture waiting in the dialog (#1106); it leaves only on Send. */
    val attachedPicture: String? = null
) {
    /** A SIM line is the carrier line: its picture goes as one group MMS (#1106). */
    val isCarrierLine: Boolean get() = selectedAccountId.startsWith("carrier:")

    /**
     * Recipients of a SIM picture: 1..10 distinct people, as the group MMS
     * behind [attachedPicture] carries them. A SIP line has no such count
     * here: its provider send validates the single target itself.
     */
    val simPictureRecipientCount: Int?
        get() = if (attachedPicture != null && isCarrierLine) {
            CarrierSmsHistoryMapper.distinctRecipients(target).size
        } else {
            null
        }

    /** True when a SIM picture names more people than one group MMS carries. */
    val showTooManyPictureRecipientsWarning: Boolean
        get() = (simPictureRecipientCount ?: 0) > CarrierSmsHistoryMapper.MAX_GROUP_MMS_RECIPIENTS

    /**
     * Original rule (untrimmed `isNotBlank` checks), plus a picture: selected
     * id non-blank && REGISTERED && target non-blank && (body non-blank or a
     * picture attached) && a SIM picture within the 1..10 recipient count.
     */
    val canSend: Boolean
        get() = !sending && selectedAccountId.isNotBlank() &&
            selectedRegistration == RegistrationKind.REGISTERED &&
            target.isNotBlank() &&
            (body.isNotBlank() || attachedPicture != null) &&
            (simPictureRecipientCount == null ||
                simPictureRecipientCount in 1..CarrierSmsHistoryMapper.MAX_GROUP_MMS_RECIPIENTS)

    val trimmedTarget: String get() = target.trim()
    val trimmedBody: String get() = body.trim()

    /** Non-blank-only view of [errorText], matching the original visibility check. */
    val visibleErrorText: String? get() = errorText?.takeIf { it.isNotBlank() }

    /** Original offline warning is shown whenever the selected account is not REGISTERED. */
    val showOfflineWarning: Boolean get() = selectedRegistration != RegistrationKind.REGISTERED

    /** Send arguments (trimmed target/body, as original), or null while [!canSend]. */
    fun sendPayloadOrNull(): NewMessageSendPayload? =
        if (canSend) {
            NewMessageSendPayload(selectedAccountId, trimmedTarget, trimmedBody, attachedPicture)
        } else {
            null
        }
}

@Immutable
data class NewMessageSendPayload(
    val accountId: String,
    val target: String,
    val body: String,
    /** Picture waiting to leave with [body] on Send (#1106); null for a text only. */
    val pictureUri: String? = null
)

// ---------------------------------------------------------------------------
// Events + reducers (pure; lead wires them to Compose state)
// ---------------------------------------------------------------------------

sealed interface ThreadUiEvent {
    /** Composer text changed. Original also cleared the send error. */
    data class DraftChanged(val text: String) : ThreadUiEvent

    /** External availability (account present + enabled + REGISTERED) changed. */
    data class IsOnlineChanged(val isOnline: Boolean) : ThreadUiEvent

    /** Whether a picture goes with the draft; false also removes the attached one. */
    data class PictureChanged(val hasPicture: Boolean) : ThreadUiEvent

    /** The user picked a picture; nothing is sent yet. */
    data class PictureAttached(val uri: String) : ThreadUiEvent

    data object PictureSendStarted : ThreadUiEvent

    /** Result of sending the attached picture with [words]. */
    data class PictureSendSettled(val words: String, val outcome: SendOutcome) : ThreadUiEvent

    /**
     * A send attempt finished. [clearDraftOnSuccess] is true for the composer
     * path (original cleared the draft) and false for message retry
     * (original kept the draft, only cleared/set the error).
     */
    data class SendOutcomeReceived(
        val outcome: SendOutcome,
        val clearDraftOnSuccess: Boolean
    ) : ThreadUiEvent

    /** A send whose outcome comes later has begun: the composer is free for the next text. */
    data object SendStarted : ThreadUiEvent

    /** The outcome of an earlier [SendStarted]; [text] is what was sent. */
    data class SendSettled(val text: String, val outcome: SendOutcome) : ThreadUiEvent

    /** Convenience: failed send/retry keeps the draft and sets the error. */
    data class SendFailed(val reason: String) : ThreadUiEvent

    /** Convenience success: error cleared; draft cleared only if requested. */
    data class SendSucceeded(val clearDraftOnSuccess: Boolean = true) : ThreadUiEvent

    /** Long-press on a bubble. [stableKey] disambiguates duplicate [messageId]s. */
    data class MessageLongPressed(
        val messageId: String,
        val stableKey: String
    ) : ThreadUiEvent {
        constructor(messageId: String) : this(messageId, stableKey = messageId)
    }

    /** Action dialog dismissed (including after copy/delete). */
    data object ActionDismissed : ThreadUiEvent
}

fun reduceThreadUiState(state: ThreadUiState, event: ThreadUiEvent): ThreadUiState =
    when (event) {
        is ThreadUiEvent.DraftChanged -> state.copy(draft = event.text, sendError = null)
        is ThreadUiEvent.IsOnlineChanged -> state.copy(isOnline = event.isOnline)
        is ThreadUiEvent.PictureChanged -> state.copy(
            hasPicture = event.hasPicture,
            attachedPicture = state.attachedPicture.takeIf { event.hasPicture }
        )
        is ThreadUiEvent.PictureAttached ->
            state.copy(hasPicture = true, attachedPicture = event.uri, sendError = null)
        ThreadUiEvent.PictureSendStarted -> state.copy(sendingPicture = true, sendError = null)
        is ThreadUiEvent.PictureSendSettled -> when (val outcome = event.outcome) {
            is SendOutcome.Dispatched -> state.copy(
                // Words typed while the picture was leaving stay.
                draft = if (state.draft.trim() == event.words) "" else state.draft,
                hasPicture = false,
                attachedPicture = null,
                sendingPicture = false
            )
            // Picture and words stay, so Send can be tried again.
            is SendOutcome.Failed -> state.copy(sendError = outcome.reason, sendingPicture = false)
        }
        is ThreadUiEvent.SendOutcomeReceived ->
            applyThreadSendOutcome(state, event.outcome, event.clearDraftOnSuccess)
        ThreadUiEvent.SendStarted -> state.copy(draft = "", sendError = null)
        is ThreadUiEvent.SendSettled -> when (val outcome = event.outcome) {
            is SendOutcome.Dispatched -> state // a newer draft, or an earlier text's error, stays
            is SendOutcome.Failed -> state.copy(
                draft = if (outcome.textStaysOut) {
                    state.draft
                } else {
                    listOf(event.text, state.draft).filter { it.isNotBlank() }.joinToString("\n")
                },
                sendError = outcome.reason
            )
        }
        is ThreadUiEvent.SendFailed -> state.copy(sendError = event.reason)
        is ThreadUiEvent.SendSucceeded ->
            state.copy(draft = if (event.clearDraftOnSuccess) "" else state.draft, sendError = null)
        is ThreadUiEvent.MessageLongPressed ->
            state.copy(actionMessageId = event.messageId, actionMessageKey = event.stableKey)
        ThreadUiEvent.ActionDismissed ->
            state.copy(actionMessageId = null, actionMessageKey = null)
    }

/**
 * Applies a send result the way the original imperative code did:
 * dispatched clears the error (and the draft only for the composer path);
 * failed sets the error and always preserves the draft.
 */
fun applyThreadSendOutcome(
    state: ThreadUiState,
    outcome: SendOutcome,
    clearDraftOnSuccess: Boolean
): ThreadUiState =
    when (outcome) {
        is SendOutcome.Dispatched -> state.copy(
            draft = if (clearDraftOnSuccess) "" else state.draft,
            sendError = null
        )
        is SendOutcome.Failed -> state.copy(sendError = outcome.reason)
    }

sealed interface NewMessageUiEvent {
    /** Chip tap. Original also cleared the error; [registrationKind] is that account's kind. */
    data class AccountSelected(
        val accountId: String,
        val registrationKind: RegistrationKind
    ) : NewMessageUiEvent

    /** External registration state of the selected account changed (error preserved). */
    data class RegistrationChanged(val registrationKind: RegistrationKind) : NewMessageUiEvent

    data class TargetChanged(val text: String) : NewMessageUiEvent
    data class BodyChanged(val text: String) : NewMessageUiEvent

    /** The user picked a picture; nothing is sent yet (#1106). */
    data class PictureAttached(val uri: String) : NewMessageUiEvent

    data object PictureRemoved : NewMessageUiEvent
    data object SendStarted : NewMessageUiEvent
    data class SendFailed(val reason: String) : NewMessageUiEvent

    /** Dispatched clears the error (lead then dismisses); Failed sets it. */
    data class SendOutcomeReceived(val outcome: SendOutcome) : NewMessageUiEvent
}

fun reduceNewMessageUiState(state: NewMessageUiState, event: NewMessageUiEvent): NewMessageUiState =
    when (event) {
        is NewMessageUiEvent.AccountSelected -> state.copy(
            selectedAccountId = event.accountId,
            selectedRegistration = event.registrationKind,
            errorText = null,
            draftStarted = true
        )
        is NewMessageUiEvent.RegistrationChanged ->
            state.copy(selectedRegistration = event.registrationKind)
        is NewMessageUiEvent.TargetChanged ->
            state.copy(target = event.text, errorText = null, draftStarted = true)
        is NewMessageUiEvent.BodyChanged ->
            state.copy(body = event.text, errorText = null, draftStarted = true)
        is NewMessageUiEvent.PictureAttached ->
            state.copy(attachedPicture = event.uri, errorText = null, draftStarted = true)
        NewMessageUiEvent.PictureRemoved ->
            state.copy(attachedPicture = null, errorText = null)
        NewMessageUiEvent.SendStarted -> state.copy(errorText = null, sending = true)
        is NewMessageUiEvent.SendFailed -> state.copy(errorText = event.reason, sending = false)
        is NewMessageUiEvent.SendOutcomeReceived -> when (val outcome = event.outcome) {
            is SendOutcome.Dispatched ->
                state.copy(errorText = null, sending = false, attachedPicture = null)
            // Picture and words stay, so Send can be tried again.
            is SendOutcome.Failed -> state.copy(errorText = outcome.reason, sending = false)
        }
    }

// ---------------------------------------------------------------------------
// Pure helpers (exact original semantics)
// ---------------------------------------------------------------------------

/** First letter-or-digit of [displayName], uppercased, or "?" — verbatim original. */
fun initialFor(displayName: String): String =
    displayName.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"

/**
 * Account label with the original "SIP" fallback. Null-only: a present-but-blank
 * label stays blank, exactly like `accountLabels[id] ?: "SIP"` in the original.
 */
fun accountLabelOrFallback(label: String?): String = label ?: "SIP"

/** Body as sent by the original send handlers. */
fun trimForSend(text: String): String = text.trim()

/** Exact original thread-header subtitle: `"<label> • <remoteAddress>"`. */
fun threadHeaderSubtitle(accountLabel: String?, remoteAddress: String): String =
    "${accountLabelOrFallback(accountLabel)} • $remoteAddress"

/** `account.enabled && state == REGISTERED`. */
fun isOnline(accountEnabled: Boolean, registrationKind: RegistrationKind): Boolean =
    accountEnabled && registrationKind == RegistrationKind.REGISTERED

/** Thread-header form: `account != null && account.enabled && state == REGISTERED`. */
fun isOnline(
    accountPresent: Boolean,
    accountEnabled: Boolean,
    registrationKind: RegistrationKind
): Boolean =
    accountPresent && accountEnabled && registrationKind == RegistrationKind.REGISTERED

/**
 * Exact original default-account choice over the ENABLED accounts (caller filters):
 * first REGISTERED, else first enabled, else "".
 */
fun defaultAccountId(
    enabledAccountIds: List<String>,
    registrationKindsById: Map<String, RegistrationKind>
): String =
    enabledAccountIds.firstOrNull { registrationKindsById[it] == RegistrationKind.REGISTERED }
        ?: enabledAccountIds.firstOrNull()
        ?: ""

/**
 * Sender a new message opens with (#820). [options] are the lines on offer now.
 *
 * The last-used sender wins while it can send. If it was removed, disabled or is
 * not registered, the [defaultId] rule applies. When the default cannot send
 * either, the last-used line is kept (with its offline warning): switching
 * identity would gain nothing.
 */
fun composerSenderId(
    lastUsedId: String?,
    options: List<AccountOptionUi>,
    defaultId: String
): String {
    val lastUsed = options.firstOrNull { it.id == lastUsedId } ?: return defaultId
    val default = options.firstOrNull { it.id == defaultId }
    val defaultCanSend = default?.isRegistered == true
    return when {
        lastUsed.isRegistered -> lastUsed.id
        default?.registrationKind == RegistrationKind.REGISTERING ->
            if (lastUsed.registrationKind == RegistrationKind.REGISTERING) lastUsed.id else defaultId
        !defaultCanSend -> lastUsed.id
        else -> defaultId
    }
}

/**
 * Applies [composerSenderId] to an open composer. Lines may still be registering
 * when it opens, so an untouched composer follows the rule; a started draft
 * never changes its sender by itself (#820).
 */
fun withComposerSender(state: NewMessageUiState, senderId: String): NewMessageUiState =
    if (state.draftStarted) state else state.copy(selectedAccountId = senderId)

/** Registration of the chosen sender; a line no longer on offer cannot send. */
fun senderRegistrationKind(options: List<AccountOptionUi>, senderId: String): RegistrationKind =
    options.firstOrNull { it.id == senderId }?.registrationKind ?: RegistrationKind.UNREGISTERED

/**
 * LazyColumn key for a message. [occurrenceIndex] is the 0-based occurrence of
 * this raw id among equal ids in list order: 0 keeps the bare id (the original
 * key for the common unique-id case), later occurrences get `"<id>#<n>"`.
 */
fun stableMessageKey(messageId: String, occurrenceIndex: Int): String {
    require(occurrenceIndex >= 0) { "occurrenceIndex must be >= 0" }
    return if (occurrenceIndex == 0) messageId else "$messageId#$occurrenceIndex"
}

/**
 * Unique keys for [messageIds], same size and order, duplicates kept.
 * Also survives adversarial ids (e.g. a real id literally equal to a generated
 * `"<id>#1"` key) by bumping the suffix until unused.
 */
fun stableMessageKeys(messageIds: List<String>): List<String> {
    val occurrenceById = mutableMapOf<String, Int>()
    val used = mutableSetOf<String>()
    return messageIds.map { id ->
        val occurrence = occurrenceById[id] ?: 0
        occurrenceById[id] = occurrence + 1
        var suffix = occurrence
        var candidate = stableMessageKey(id, suffix)
        while (candidate in used) {
            suffix++
            candidate = "$id#$suffix"
        }
        used += candidate
        candidate
    }
}

/** Finds the long-pressed message: unique stable key first, raw id as fallback. */
fun resolveActionMessage(items: List<MessageItemUi>, state: ThreadUiState): MessageItemUi? =
    items.firstOrNull { it.stableKey == state.actionMessageKey }
        ?: items.firstOrNull { it.id == state.actionMessageId }

// ---------------------------------------------------------------------------
// Conversation scroll-to-bottom decision (#1118)
// ---------------------------------------------------------------------------

/**
 * Pure scroll-to-bottom decision for an open conversation (issue #1118).
 *
 * The list must not jump while the user reads older messages: a new message
 * scrolls to the bottom only when the viewport is already at the end, or when
 * the user's own outgoing message just landed (they sent it, so they expect it
 * at the bottom). Deleting a message never scrolls, and same-size updates whose
 * newest message did not change (status ticks) never scroll either.
 *
 * Past the 200-message load window the count does not grow when a message
 * arrives (the oldest drops out of the window), so the caller keys the trigger
 * on the newest message identity change ([newestChanged]) instead of count
 * growth; a same-size rotation with a new newest message follows the same
 * at-bottom / own-outgoing rule as growth.
 *
 * @param previousSize size of the message list before this change, or null on
 *   the first composition of the thread (open/reopen: go to the newest message).
 * @param newSize size of the message list now.
 * @param wasAtBottom false exactly when content below the viewport still exists
 *   (`LazyListState.canScrollForward` == true).
 * @param lastItemIsOwn whether the last bubble is outgoing ([MessageItemUi.isOutgoing]).
 * @param newestChanged whether the newest message identity changed since the
 *   previous composition (id/timestamp/content key); false for status ticks and
 *   other same-message updates.
 * @param previousNewestGone true when the message that was the newest before
 *   this change is no longer in the list (it was deleted): the list must never
 *   jump to the bottom for a deletion, whatever the sizes.
 * @return true iff the conversation should scroll to its last item.
 */
fun conversationScrollDecision(
    previousSize: Int?,
    newSize: Int,
    wasAtBottom: Boolean,
    lastItemIsOwn: Boolean,
    newestChanged: Boolean = true,
    previousNewestGone: Boolean = false
): Boolean {
    if (newSize <= 0) return false
    if (previousSize == null) return true // first load / reopened thread: open at the newest message
    if (previousNewestGone) return false // the end message was removed: never jump for a delete
    if (newSize < previousSize) return false // delete (shrink) never scrolls
    if (newSize == previousSize) {
        // Same count: a status tick (newest unchanged) never scrolls; a window
        // rotation past the 200 cap (oldest out, new newest in) follows the
        // same at-bottom / own-outgoing rule as growth.
        return newestChanged && (wasAtBottom || lastItemIsOwn)
    }
    return wasAtBottom || lastItemIsOwn
}
