package org.evensteven.phone.ui.messages

import org.evensteven.smsprovider.InboundMmsMessage
import org.evensteven.smsprovider.InboundMmsRecord
import org.evensteven.smsprovider.InboundMmsTransferState
import org.evensteven.smsprovider.MmsPartPreview
import org.evensteven.smsprovider.MmsPartType
import org.evensteven.smsprovider.MmsThreadKey
import org.evensteven.smsprovider.MmsTransferFailure

/**
 * Pure UI state for one inbound MMS message (issue #42 residual slice).
 *
 * Android-free and Compose-free: this file only maps transfer states to
 * what a future Messages screen may render and which explicit user action
 * is available. Wired by the proof-flavor card host (MmsCardHost, app module)
 * for `mms:` threads only; no other MessagesTab surface or app-side
 * repository consumes it.
 *
 * Download is always an explicit user action: PENDING_DOWNLOAD offers
 * "Download now", FAILED offers "Retry", and no state auto-starts a fetch.
 * Opening an attachment is possible only for a READY message carrying a
 * non-text part while access is held and the message is not dismissed;
 * [openDisabledReason] says exactly why not otherwise. Dismiss and
 * role-loss events emit a single [MmsMessageUiEffect.RELEASE_TEMP] effect
 * (exactly once per state lineage); the caller owns invoking the temp
 * release callback for that effect.
 *
 * No [toString] here prints a participant, part name, locator or body:
 * the thread key is its participant hash, and previews print presence
 * only.
 */

/** Explicit primary action a message row may offer, if any. */
enum class MmsMessagePrimaryAction {
    /** Render "Download now" (PENDING_DOWNLOAD only). */
    DOWNLOAD_NOW,

    /** Render "Retry" (FAILED only). */
    RETRY,
}

/** Why "Open attachment" is disabled; null when it is enabled. */
enum class MmsOpenDisabledReason {
    /** The message was dismissed. */
    DISMISSED,

    /** Access is unavailable (revoked transfer state or role lost). */
    ACCESS_UNAVAILABLE,

    /** The transfer is not READY yet (pending, downloading or failed). */
    NOT_READY,

    /** READY, but no part is an openable attachment (text only). */
    NO_ATTACHMENT,
}

/** Inputs to [MmsMessageUiReducer]. */
sealed interface MmsMessageUiEvent {

    /** User pressed "Download now". */
    data object DownloadNow : MmsMessageUiEvent

    /** User pressed "Retry". */
    data object Retry : MmsMessageUiEvent

    /** The controller reports the download started. */
    data object DownloadStarted : MmsMessageUiEvent

    /** The controller reports READY. */
    data object DownloadSucceeded : MmsMessageUiEvent

    /** The controller reports a failed attempt. */
    data class DownloadFailed(val failure: MmsTransferFailure) : MmsMessageUiEvent

    /** Access was revoked; the message becomes UNAVAILABLE. */
    data object AccessRevoked : MmsMessageUiEvent

    /** The user dismissed the message; temp storage may be released. */
    data object Dismiss : MmsMessageUiEvent

    /** The hosting role was lost; temp storage may be released. */
    data object RoleLost : MmsMessageUiEvent
}

/** Side effect a caller must perform after [MmsMessageUiReducer.reduce]. */
enum class MmsMessageUiEffect {
    NONE,

    /** Start the transfer download for this message. */
    START_DOWNLOAD,

    /** Invoke the temp-release callback for this message (once). */
    RELEASE_TEMP,
}

/**
 * Immutable render state for one MMS message row.
 *
 * [primaryAction], [canOpenAttachment] and [openDisabledReason] are
 * derived from the stored fields on every read, so they can never drift
 * from the transfer state.
 */
data class MmsMessageUiState(
    val threadKey: MmsThreadKey,
    val transferState: InboundMmsTransferState,
    val failure: MmsTransferFailure?,
    val previews: List<MmsPartPreview>,
    val hasAttachment: Boolean,
    val accessAvailable: Boolean = true,
    val dismissed: Boolean = false,
    val tempReleaseRequested: Boolean = false,
) {
    /** Explicit action to offer, or null for DOWNLOADING/READY/UNAVAILABLE. */
    val primaryAction: MmsMessagePrimaryAction?
        get() = when {
            dismissed || !accessAvailable -> null
            transferState == InboundMmsTransferState.PENDING_DOWNLOAD ->
                MmsMessagePrimaryAction.DOWNLOAD_NOW
            transferState == InboundMmsTransferState.FAILED ->
                MmsMessagePrimaryAction.RETRY
            else -> null
        }

    /** Whether "Open attachment" may be tapped. */
    val canOpenAttachment: Boolean
        get() = openDisabledReason == null

    /** Why "Open attachment" is disabled, or null when enabled. */
    val openDisabledReason: MmsOpenDisabledReason?
        get() = when {
            dismissed -> MmsOpenDisabledReason.DISMISSED
            !accessAvailable ||
                transferState == InboundMmsTransferState.UNAVAILABLE ->
                MmsOpenDisabledReason.ACCESS_UNAVAILABLE
            transferState != InboundMmsTransferState.READY ->
                MmsOpenDisabledReason.NOT_READY
            !hasAttachment -> MmsOpenDisabledReason.NO_ATTACHMENT
            else -> null
        }

    override fun toString(): String =
        "MmsMessageUiState(threadKey=$threadKey, state=$transferState, " +
            "failure=$failure, previewCount=${previews.size}, " +
            "hasAttachment=$hasAttachment, accessAvailable=$accessAvailable, " +
            "dismissed=$dismissed, tempReleaseRequested=$tempReleaseRequested)"

    companion object {

        /** Render state for [message] as currently modelled. */
        fun from(message: InboundMmsMessage): MmsMessageUiState =
            MmsMessageUiState(
                threadKey = MmsThreadKey.fromMessage(message),
                transferState = message.transferState,
                failure = message.failure,
                previews = message.preview(),
                hasAttachment = message.parts.any {
                    it.part.type != MmsPartType.TEXT
                },
                accessAvailable =
                    message.transferState != InboundMmsTransferState.UNAVAILABLE,
            )

        /** Render state for a transfer [record]'s current message. */
        fun from(record: InboundMmsRecord): MmsMessageUiState =
            from(record.message)
    }
}

/** Result of one reduction: next state plus the effect to perform. */
data class MmsMessageUiStep(
    val state: MmsMessageUiState,
    val effect: MmsMessageUiEffect,
)

/** Pure reducer: same state + event always yields the same step. */
object MmsMessageUiReducer {

    fun reduce(state: MmsMessageUiState, event: MmsMessageUiEvent): MmsMessageUiStep =
        when (event) {
            MmsMessageUiEvent.DownloadNow ->
                if (state.primaryAction == MmsMessagePrimaryAction.DOWNLOAD_NOW) {
                    MmsMessageUiStep(
                        state.copy(
                            transferState = InboundMmsTransferState.DOWNLOADING,
                            failure = null,
                        ),
                        MmsMessageUiEffect.START_DOWNLOAD,
                    )
                } else {
                    MmsMessageUiStep(state, MmsMessageUiEffect.NONE)
                }

            MmsMessageUiEvent.Retry ->
                if (state.primaryAction == MmsMessagePrimaryAction.RETRY) {
                    MmsMessageUiStep(
                        state.copy(
                            transferState = InboundMmsTransferState.DOWNLOADING,
                            failure = null,
                        ),
                        MmsMessageUiEffect.START_DOWNLOAD,
                    )
                } else {
                    MmsMessageUiStep(state, MmsMessageUiEffect.NONE)
                }

            MmsMessageUiEvent.DownloadStarted ->
                if (state.transferState ==
                    InboundMmsTransferState.PENDING_DOWNLOAD ||
                    state.transferState == InboundMmsTransferState.FAILED
                ) {
                    MmsMessageUiStep(
                        state.copy(
                            transferState = InboundMmsTransferState.DOWNLOADING,
                        ),
                        MmsMessageUiEffect.NONE,
                    )
                } else {
                    MmsMessageUiStep(state, MmsMessageUiEffect.NONE)
                }

            MmsMessageUiEvent.DownloadSucceeded ->
                if (state.transferState == InboundMmsTransferState.DOWNLOADING) {
                    MmsMessageUiStep(
                        state.copy(
                            transferState = InboundMmsTransferState.READY,
                            failure = null,
                        ),
                        MmsMessageUiEffect.NONE,
                    )
                } else {
                    MmsMessageUiStep(state, MmsMessageUiEffect.NONE)
                }

            is MmsMessageUiEvent.DownloadFailed ->
                if (state.transferState == InboundMmsTransferState.DOWNLOADING) {
                    MmsMessageUiStep(
                        state.copy(
                            transferState = InboundMmsTransferState.FAILED,
                            failure = event.failure,
                        ),
                        MmsMessageUiEffect.NONE,
                    )
                } else {
                    MmsMessageUiStep(state, MmsMessageUiEffect.NONE)
                }

            MmsMessageUiEvent.AccessRevoked ->
                MmsMessageUiStep(
                    state.copy(
                        transferState = InboundMmsTransferState.UNAVAILABLE,
                        failure = MmsTransferFailure.ACCESS_REVOKED,
                        accessAvailable = false,
                    ),
                    MmsMessageUiEffect.NONE,
                )

            MmsMessageUiEvent.Dismiss -> releaseTemp(
                state.copy(dismissed = true),
            )

            MmsMessageUiEvent.RoleLost -> releaseTemp(
                state.copy(accessAvailable = false),
            )
        }

    /** Emit RELEASE_TEMP only on the first dismiss/role-loss of a lineage. */
    private fun releaseTemp(state: MmsMessageUiState): MmsMessageUiStep =
        if (state.tempReleaseRequested) {
            MmsMessageUiStep(state, MmsMessageUiEffect.NONE)
        } else {
            MmsMessageUiStep(
                state.copy(tempReleaseRequested = true),
                MmsMessageUiEffect.RELEASE_TEMP,
            )
        }
}
