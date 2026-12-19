package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport

/**
 * Transport-free persistence contract for VoIP text messages (#18).
 *
 * Implementations persist messages and conversations; this contract carries
 * no transport dispatch, no SIP engine and no Android types. Thread keys are
 * account-scoped (see [VoipMessageThreading.threadKeyOf]). `record*` methods
 * return the persisted message. A `timestampMs` of `null` means "now" and is
 * resolved by the store's clock before constructing the message.
 */
interface VoipMessageStore {
    fun recordIncoming(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        externalId: String = "",
        timestampMs: Long? = null,
        isRead: Boolean = false,
    ): VoipMessage

    fun recordOutgoing(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        status: VoipMessageStatus = VoipMessageStatus.SENDING,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        externalId: String = "",
        errorDetail: String = "",
        timestampMs: Long? = null,
    ): VoipMessage

    fun updateStatus(messageId: String, status: VoipMessageStatus, errorDetail: String = "")

    fun markThreadRead(threadKey: String)

    fun getMessagesForThread(threadKey: String, limit: Int = 200): List<VoipMessage>

    fun deleteMessage(messageId: String)

    fun deleteThread(threadKey: String)

    fun migrateThreadsForAccountDomain(accountId: String, accountDomain: String)

    /** Latest conversation snapshot (adapter publishes the same list as a StateFlow). */
    fun conversationList(): List<VoipConversation>

    fun unreadTotal(): Int
}

/**
 * Pure constructors extracting the message-building policy from the app's
 * [VoipMessageRepository.recordIncoming] / `recordOutgoing` (#18). Clock and
 * id generation are injected so this stays deterministic on plain JVM.
 */
object VoipMessageFactory {

    fun incoming(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        externalId: String = "",
        timestampMs: Long,
        newId: () -> String,
        isRead: Boolean = false,
    ): VoipMessage {
        val cleanRemote = VoipMessageThreading.normalizeRemoteAddress(remoteAddress)
        return VoipMessage(
            id = externalId.ifBlank { newId() },
            threadKey = VoipMessageThreading.threadKeyOf(accountId, cleanRemote),
            accountId = accountId,
            remoteAddress = cleanRemote,
            remoteDisplayName = remoteDisplayName.trim().ifBlank { cleanRemote },
            body = body,
            direction = VoipMessageDirection.INCOMING,
            status = VoipMessageStatus.RECEIVED,
            transport = transport,
            timestampMs = timestampMs,
            isRead = isRead,
        )
    }

    fun outgoing(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        status: VoipMessageStatus = VoipMessageStatus.SENDING,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        externalId: String = "",
        errorDetail: String = "",
        timestampMs: Long,
        newId: () -> String,
    ): VoipMessage {
        val cleanRemote = VoipMessageThreading.normalizeRemoteAddress(remoteAddress)
        return VoipMessage(
            id = externalId.ifBlank { newId() },
            threadKey = VoipMessageThreading.threadKeyOf(accountId, cleanRemote),
            accountId = accountId,
            remoteAddress = cleanRemote,
            remoteDisplayName = remoteDisplayName.trim().ifBlank { cleanRemote },
            body = body,
            direction = VoipMessageDirection.OUTGOING,
            status = status,
            transport = transport,
            timestampMs = timestampMs,
            isRead = true,
            errorDetail = errorDetail,
        )
    }
}
