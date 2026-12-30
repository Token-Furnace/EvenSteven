package org.evensteven.phone.ui.messages

import org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage

/** A role or consent change can arrive before the asynchronous carrier reload finishes. */
internal fun blockedCarrierRowsForDisplay(
    cached: List<VoipMessage>,
    roleHeld: Boolean,
    textsAgreed: Boolean,
): List<VoipMessage> = if (roleHeld && textsAgreed) cached else emptyList()

/** The merged list is newest first by persisted sequence, even after a clock change. */
internal fun List<VoipConversation>.withSingleBlockedFolder(label: String): List<VoipConversation> {
    var folderSeen = false
    return mapNotNull { conversation ->
        when {
            conversation.threadKey != BLOCKED_THREAD_KEY -> conversation
            folderSeen -> null
            else -> {
                folderSeen = true
                conversation.copy(
                    remoteDisplayName = label,
                    lastMessagePreview = buildString {
                        append(conversation.remoteAddress)
                        if (conversation.lastMessagePreview.isNotBlank()) {
                            append(" · ").append(conversation.lastMessagePreview)
                        }
                    }.take(100),
                    unreadCount = 0,
                )
            }
        }
    }
}
