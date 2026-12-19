package org.evensteven.phone.ui.messages

import org.evensteven.smsprovider.InboundMmsTransferState
import org.evensteven.smsprovider.MmsPartPreview

/** Render-ready kind for the primary MMS action. */
enum class MmsActionKind {
    NONE,
    DOWNLOAD_NOW,
    RETRY,
}

/** Render-ready transfer status for an MMS message row. */
enum class MmsTransferStatusKind {
    PENDING_DOWNLOAD,
    DOWNLOADING,
    READY,
    FAILED,
    UNAVAILABLE,
}

/** Neutral attachment category derived from a part content type. */
enum class MmsAttachmentBadgeKind {
    NONE,
    IMAGE,
    AUDIO,
    VIDEO,
    FILE,
    UNSUPPORTED,
}

/**
 * Pure, render-ready view state for one MMS message row.
 *
 * Carries no participant ids, locators, names, or body text. It is safe to
 * log and safe to hand to UI rendering code that selects neutral string
 * resources.
 */
data class MmsMessageDisplayModel(
    val transferStatus: MmsTransferStatusKind,
    val action: MmsActionKind,
    val attachmentBadge: MmsAttachmentBadgeKind,
    val showAttachmentPlaceholder: Boolean,
    val participantCount: Int,
    val isGroup: Boolean,
    val canOpenAttachment: Boolean,
)

/**
 * Maps [MmsMessageUiState] to a clean display model for message thread/row
 * rendering. Pure JVM: no Android, no Compose, no string formatting.
 */
object MmsMessageDisplayMapper {

    fun map(state: MmsMessageUiState): MmsMessageDisplayModel {
        val transferStatus = when (state.transferState) {
            InboundMmsTransferState.PENDING_DOWNLOAD -> MmsTransferStatusKind.PENDING_DOWNLOAD
            InboundMmsTransferState.DOWNLOADING -> MmsTransferStatusKind.DOWNLOADING
            InboundMmsTransferState.READY -> MmsTransferStatusKind.READY
            InboundMmsTransferState.FAILED -> MmsTransferStatusKind.FAILED
            InboundMmsTransferState.UNAVAILABLE -> MmsTransferStatusKind.UNAVAILABLE
        }
        val action = when (state.primaryAction) {
            MmsMessagePrimaryAction.DOWNLOAD_NOW -> MmsActionKind.DOWNLOAD_NOW
            MmsMessagePrimaryAction.RETRY -> MmsActionKind.RETRY
            null -> MmsActionKind.NONE
        }
        val badge = attachmentBadgeFor(state.previews, state.hasAttachment)
        return MmsMessageDisplayModel(
            transferStatus = transferStatus,
            action = action,
            attachmentBadge = badge,
            showAttachmentPlaceholder = state.hasAttachment,
            participantCount = state.threadKey.participantCount,
            isGroup = state.threadKey.isGroup,
            canOpenAttachment = state.canOpenAttachment,
        )
    }

    /**
     * Picks a neutral badge for the first non-text attachment preview. Returns
     * [MmsAttachmentBadgeKind.NONE] when there is no attachment.
     */
    fun attachmentBadgeFor(
        previews: List<MmsPartPreview>,
        hasAttachment: Boolean,
    ): MmsAttachmentBadgeKind {
        if (!hasAttachment) return MmsAttachmentBadgeKind.NONE
        val attachment = previews.firstOrNull { !isTextContentType(it.contentType) }
            ?: return MmsAttachmentBadgeKind.FILE
        return badgeForContentType(attachment.contentType)
    }

    /** Maps a MIME content type to a neutral badge category. */
    fun badgeForContentType(contentType: String): MmsAttachmentBadgeKind {
        val normalized = contentType.trim().lowercase()
        return when {
            normalized.startsWith("image/") -> MmsAttachmentBadgeKind.IMAGE
            normalized.startsWith("audio/") -> MmsAttachmentBadgeKind.AUDIO
            normalized.startsWith("video/") -> MmsAttachmentBadgeKind.VIDEO
            normalized.startsWith("application/") -> MmsAttachmentBadgeKind.FILE
            normalized.startsWith("text/") -> MmsAttachmentBadgeKind.NONE
            normalized.isBlank() -> MmsAttachmentBadgeKind.UNSUPPORTED
            else -> MmsAttachmentBadgeKind.UNSUPPORTED
        }
    }

    private fun isTextContentType(contentType: String): Boolean =
        contentType.trim().lowercase().startsWith("text/")
}
