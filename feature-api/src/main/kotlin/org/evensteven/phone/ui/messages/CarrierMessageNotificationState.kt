package org.evensteven.phone.ui.messages

/**
 * Pure UI state for carrier-messaging notification + inline quick-reply
 * (issue #450), layered on top of the pure MMS UI state in
 * [MmsMessageUiState] and the thread key model in `smsprovider.MmsThreadKey`.
 *
 * Android-free and Compose-free: no `android.*` imports and no Android
 * types anywhere in this file. Derived values are computed on read so
 * they can never drift from their stored inputs.
 *
 * Silence discipline (issue #448 / #34): a message whose sender is
 * screened or blocked NEVER emits an alert/notification and NEVER counts
 * towards the unread badge. Suppressed messages are recorded in the
 * state (so the UI can show that something arrived) but their content
 * (body, attachment summary) is dropped at record time and is never
 * rendered, also never alerted, and never increments [totalUnread]
 * (per-message exclusion; a thread's earlier allowed unread is kept).
 *
 * Lockscreen privacy: [PrivacyMode.REDACTED] hides the sender name, body,
 * attachment summary and timestamp; [PrivacyMode.PUBLIC] renders them.
 *
 * No [toString] in this file prints a participant id, sender display name,
 * body, attachment summary or raw timestamp: projection [toString]s print
 * presence only. The raw timestamp lives on the model field
 * [CarrierThreadState.lastTimestampMs]; the preview projection renders it
 * only in [PrivacyMode.PUBLIC].
 */

/** Lockscreen privacy mode (issue #450). */
enum class PrivacyMode {
    /** Sender, preview and attachment details are shown. */
    PUBLIC,

    /** Sender, body, attachment details and timestamp are hidden. */
    REDACTED,
}

/** Coarse kind of a single thread message; keeps group/direct threads distinct. */
enum class CarrierMessageKind {
    SMS,
    MMS,
}

/**
 * Attachment summary derived from an MMS part list. Only counts and a coarse
 * noun are kept: never a file name, a locator or a body.
 *
 * - one image attachment: "Photo"
 * - one non-image attachment: "Attachment"
 * - two or more attachments: "N attachments"
 * - no attachments (text-only MMS or SMS): ""
 */
object AttachmentSummaryDerivation {
    fun of(attachmentCount: Int, imageCount: Int): String = when {
        attachmentCount <= 0 -> ""
        attachmentCount == 1 && imageCount == 1 -> "Photo"
        attachmentCount == 1 -> "Attachment"
        else -> "$attachmentCount attachments"
    }
}

/**
 * Display-ready projection of one thread message: sender (or fallback),
 * preview text or MMS attachment summary, timestamp, group flag and
 * suppression flag. Fully privacy-safe: every value the caller can read
 * is already a safe projection.
 */
data class CarrierMessagePreview(
    /** Sender display name or fallback; never blank. */
    val sender: String,

    /** Body preview; blank for MMS (see [attachmentSummary]) or redacted. */
    val bodyPreview: String,

    /** MMS attachment summary ("Photo" / "N attachments"), or blank. */
    val attachmentSummary: String,

    /** Raw timestamp in epoch millis; never printed by [toString]. */
    val timestampMs: Long,

    /** Whether the thread is a group (3+ participants). */
    val isGroup: Boolean,

    /** Whether the thread is suppressed (screened/blocked sender). */
    val isSuppressed: Boolean,
) {
    override fun toString(): String =
        "CarrierMessagePreview(senderPresent=${sender.isNotBlank()}, " +
            "bodyPresent=${bodyPreview.isNotBlank()}, " +
            "attachmentSummaryPresent=${attachmentSummary.isNotBlank()}, " +
            "isGroup=$isGroup, isSuppressed=$isSuppressed)"
}

/**
 * Immutable render state for one carrier thread. [unreadCount] counts
 * unread non-suppressed messages; [dismissed] means the user opened or
 * dismissed the thread (unread count is zero, never alerts).
 *
 * [lastIsSuppressed] is set when the most recent message is from a
 * screened/blocked sender: the thread is recorded but it never alerts,
 * and the suppressed message itself never increments [unreadCount] (so
 * it contributes nothing to [CarrierMessageNotificationState.totalUnread]).
 * Unread from earlier allowed messages on the same thread is retained:
 * exclusion is per-message, not per-thread. The suppressed record also
 * blanks [lastSender]/[lastTimestampMs] at record time (review HOLD
 * #490), so no blocked-sender identity or timestamp is retained.
 */
data class CarrierThreadState(
    val threadKey: String,
    val kind: CarrierMessageKind,
    val isGroup: Boolean,
    val unreadCount: Int,
    val lastSender: String,
    val lastTimestampMs: Long,
    val lastBodyPreview: String,
    val lastAttachmentSummary: String,
    val lastIsSuppressed: Boolean,
    val dismissed: Boolean = false,
) {
    init {
        require(threadKey.isNotBlank()) { "thread key must not be blank" }
        require(unreadCount >= 0) { "unread count must not be negative" }
    }

    /** Whether this thread should emit an alert/notification right now. */
    val shouldAlert: Boolean
        get() = !dismissed && unreadCount > 0 && !lastIsSuppressed

    /**
     * Preview projection for this thread. In [PrivacyMode.REDACTED] every
     * sensitive value is replaced by a placeholder; in [PrivacyMode.PUBLIC]
     * the real values are shown (timestamp is included).
     */
    fun preview(privacy: PrivacyMode): CarrierMessagePreview =
        if (privacy == PrivacyMode.REDACTED) {
            CarrierMessagePreview(
                sender = "[Redacted]",
                bodyPreview = "[Hidden]",
                attachmentSummary = "[Hidden]",
                timestampMs = 0,
                isGroup = isGroup,
                isSuppressed = lastIsSuppressed,
            )
        } else {
            CarrierMessagePreview(
                sender = lastSender.ifBlank { "[Unknown]" },
                bodyPreview = lastBodyPreview,
                attachmentSummary = lastAttachmentSummary,
                timestampMs = lastTimestampMs,
                isGroup = isGroup,
                isSuppressed = lastIsSuppressed,
            )
        }

    override fun toString(): String =
        "CarrierThreadState(threadKeyPresent=${threadKey.isNotBlank()}, kind=$kind, " +
            "isGroup=$isGroup, unreadCount=$unreadCount, " +
            "lastSenderPresent=${lastSender.isNotBlank()}, " +
            "lastBodyPreviewPresent=${lastBodyPreview.isNotBlank()}, " +
            "lastAttachmentSummaryPresent=${lastAttachmentSummary.isNotBlank()}, " +
            "lastIsSuppressed=$lastIsSuppressed, dismissed=$dismissed)"
}

/**
 * Render state over all carrier threads. [totalUnread] is the unique unread
 * badge count; suppressed messages never increment it (exclusion is
 * per-message — a suppressed thread's prior allowed unread is retained).
 * [alertThreads] are the
 * non-suppressed, non-dismissed threads with unread > 0; [suppressedThreads]
 * are the screened/blocked threads (recorded but never alert).
 */
data class CarrierMessageNotificationState(
    val threads: List<CarrierThreadState>,
    val totalUnread: Int,
    val privacy: PrivacyMode = PrivacyMode.PUBLIC,
    val quickReplyDraft: QuickReplyDraft? = null,
) {
    /** Threads that emit an alert/notification right now. */
    fun alertThreads(): List<CarrierThreadState> =
        threads.filter { it.shouldAlert }

    /** Threads whose sender is screened/blocked; never alert. */
    fun suppressedThreads(): List<CarrierThreadState> =
        threads.filter { it.lastIsSuppressed }

    /** Threads whose unread count is zero or that are dismissed. */
    fun readThreads(): List<CarrierThreadState> =
        threads.filter { it.unreadCount == 0 || it.dismissed }

    /** MMS threads carrying an attachment summary. */
    fun mmsThreads(): List<CarrierThreadState> =
        threads.filter { it.kind == CarrierMessageKind.MMS && it.lastAttachmentSummary.isNotBlank() }

    /** True when at least one thread should alert (drives badge sound). */
    val shouldNotify: Boolean
        get() = alertThreads().isNotEmpty()

    /** Preview projection of one thread under [privacy]. */
    fun previewFor(
        threadKey: String,
        privacy: PrivacyMode = this.privacy,
    ): CarrierMessagePreview? =
        threads.firstOrNull { it.threadKey == threadKey }?.preview(privacy)

    override fun toString(): String =
        "CarrierMessageNotificationState(threadCount=${threads.size}, " +
            "totalUnread=$totalUnread, privacy=$privacy, " +
            "alertCount=${alertThreads().size}, " +
            "suppressedCount=${suppressedThreads().size}, " +
            "quickReplyDraftPresent=${quickReplyDraft != null})"
}

/**
 * A quick-reply draft: the inline reply text the user typed in the
 * notification. [isValid] is the computed validity (non-blank text); the
 * reducer always re-validates before arming.
 */
data class QuickReplyDraft(
    val threadKey: String,
    val text: String,
) {
    val isValid: Boolean
        get() = text.isNotBlank()

    override fun toString(): String =
        "QuickReplyDraft(threadKeyPresent=${threadKey.isNotBlank()}, " +
            "textPresent=${text.isNotBlank()})"
}

/** Side effect a caller must perform after a quick-reply step. */
enum class CarrierMessageNotificationEffect {
    NONE,

    /** A quick-reply draft is valid and should be sent. */
    QUICK_REPLY,
}

/** Result of one reduction step. */
data class CarrierMessageNotificationReducerResult(
    val state: CarrierMessageNotificationState,
    val effect: CarrierMessageNotificationEffect,
    val quickReplyRejected: Boolean = false,
)

/** Pure UI-state reducer for carrier notifications. */
object CarrierMessageNotificationReducer {

    /** Rebuild the state, recomputing [totalUnread] as the sum of per-thread unread counts (suppressed messages never increment theirs). */
    fun rebuild(
        threads: List<CarrierThreadState>,
        privacy: PrivacyMode = PrivacyMode.PUBLIC,
        quickReplyDraft: QuickReplyDraft? = null,
    ): CarrierMessageNotificationState {
        val total = threads.sumOf { it.unreadCount }
        return CarrierMessageNotificationState(
            threads = threads,
            totalUnread = total,
            privacy = privacy,
            quickReplyDraft = quickReplyDraft,
        )
    }

    /**
     * Merge an inbound thread message into the notification state.
     *
     * A new message whose sender is screened/blocked ([isSuppressed] = true)
     * is recorded with its sender, timestamp, body and attachment summary
     * blanked, never counts towards the badge, and never re-arms a
     * dismissed thread. A new
     * non-suppressed message increments the unread count and re-arms a
     * previously-dismissed thread (a fresh notification should appear).
     */
    fun onInboundMessage(
        state: CarrierMessageNotificationState,
        threadKey: String,
        kind: CarrierMessageKind,
        isGroup: Boolean,
        sender: String,
        bodyPreview: String,
        timestampMs: Long,
        attachmentSummary: String = "",
        isSuppressed: Boolean = false,
    ): CarrierMessageNotificationState {
        val existing = state.threads.firstOrNull { it.threadKey == threadKey }
        val newThread = if (isSuppressed) {
            if (existing != null) {
                existing.copy(
                    isGroup = isGroup,
                    // Suppressed identity is blanked at record time (review
                    // HOLD #490): neither the blocked sender nor the prior
                    // allowed sender/timestamp survives on the thread.
                    lastSender = "",
                    lastTimestampMs = 0,
                    lastBodyPreview = "",
                    lastAttachmentSummary = "",
                    lastIsSuppressed = true,
                    // unreadCount unchanged: suppressed messages never increment it
                )
            } else {
                CarrierThreadState(
                    threadKey = threadKey,
                    kind = kind,
                    isGroup = isGroup,
                    unreadCount = 0,
                    lastSender = "",
                    lastTimestampMs = 0,
                    lastBodyPreview = "",
                    lastAttachmentSummary = "",
                    lastIsSuppressed = true,
                    dismissed = false,
                )
            }
        } else if (existing != null) {
            existing.copy(
                isGroup = isGroup,
                unreadCount = existing.unreadCount + 1,
                lastSender = sender,
                lastTimestampMs = timestampMs,
                lastBodyPreview = bodyPreview,
                lastAttachmentSummary = attachmentSummary,
                lastIsSuppressed = false,
                dismissed = false, // a fresh notification re-arms the thread
            )
        } else {
            CarrierThreadState(
                threadKey = threadKey,
                kind = kind,
                isGroup = isGroup,
                unreadCount = 1,
                lastSender = sender,
                lastTimestampMs = timestampMs,
                lastBodyPreview = bodyPreview,
                lastAttachmentSummary = attachmentSummary,
                lastIsSuppressed = false,
                dismissed = false,
            )
        }
        val threads = state.threads.filterNot { it.threadKey == threadKey } + newThread
        return rebuild(threads, state.privacy, state.quickReplyDraft)
    }

    /**
     * Inline quick-reply event: validate the draft and arm it. Blank or
     * whitespace-only replies are rejected (state unchanged,
     * [CarrierMessageNotificationReducerResult.quickReplyRejected] = true).
     */
    fun onQuickReplyDraft(
        state: CarrierMessageNotificationState,
        threadKey: String,
        text: String,
    ): CarrierMessageNotificationReducerResult {
        val draft = QuickReplyDraft(threadKey, text)
        if (!draft.isValid) {
            return CarrierMessageNotificationReducerResult(
                state.copy(quickReplyDraft = null),
                CarrierMessageNotificationEffect.NONE,
                quickReplyRejected = true,
            )
        }
        return CarrierMessageNotificationReducerResult(
            state.copy(quickReplyDraft = draft),
            CarrierMessageNotificationEffect.QUICK_REPLY,
        )
    }

    /** Optimistic send of a quick-reply: the draft is cleared. */
    fun onQuickReplySent(state: CarrierMessageNotificationState): CarrierMessageNotificationState {
        if (state.quickReplyDraft == null) return state
        return state.copy(quickReplyDraft = null)
    }

    /** Mark a thread read: clear unread count, dismiss, and clear any draft. */
    fun onMarkRead(
        state: CarrierMessageNotificationState,
        threadKey: String,
    ): CarrierMessageNotificationState =
        applyMarkRead(state, threadKey, clearPreview = false)

    /** User opened the thread (notification tapped): clear unread and clear the draft. */
    fun onThreadOpened(
        state: CarrierMessageNotificationState,
        threadKey: String,
    ): CarrierMessageNotificationState =
        applyMarkRead(state, threadKey, clearPreview = true)

    /** User explicitly dismissed the notification: same as open. */
    fun onDismiss(
        state: CarrierMessageNotificationState,
        threadKey: String,
    ): CarrierMessageNotificationState =
        onThreadOpened(state, threadKey)

    /** Toggle privacy mode (lockscreen privacy switch). */
    fun onPrivacyChanged(
        state: CarrierMessageNotificationState,
        privacy: PrivacyMode,
    ): CarrierMessageNotificationState =
        state.copy(privacy = privacy)

    private fun applyMarkRead(
        state: CarrierMessageNotificationState,
        threadKey: String,
        clearPreview: Boolean,
    ): CarrierMessageNotificationState {
        val threads = state.threads.map {
            if (it.threadKey == threadKey) {
                it.copy(
                    unreadCount = 0,
                    dismissed = true,
                    lastBodyPreview = if (clearPreview) "" else it.lastBodyPreview,
                    lastAttachmentSummary = if (clearPreview) "" else it.lastAttachmentSummary,
                )
            } else it
        }
        return rebuild(threads, state.privacy, quickReplyDraft = null)
    }
}
