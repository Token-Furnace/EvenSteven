package org.evensteven.phone.model

/**
 * Transport mechanism for a VoIP text message.
 * - [SIP_SIMPLE]: Standard RFC 3428 SIP MESSAGE (works with Asterisk res_pjsip_messaging, FreeSWITCH, Kamailio, SIP-SMS gateways).
 * - [VOIP_SMS_GATEWAY]: Extensible provider transport for HTTP/API-backed VoIP SMS services.
 */
enum class VoipMessageTransport {
    SIP_SIMPLE,
    VOIP_SMS_GATEWAY,

    /**
     * Carrier SMS via the system telephony provider (issue #42
     * overnight §1-B). Appended last: transports persist by name
     * (`VoipMessageRecordMapper`), so declaration order carries no
     * storage meaning. Carrier threads use accountId
     * `carrier:<subscriptionId>` and provider-row ids `carrier:<id>`.
     */
    CARRIER_SMS,
}

enum class VoipMessageDirection {
    INCOMING,
    OUTGOING
}

/**
 * Delivery state of a VoIP text message.
 *
 * [UNKNOWN] is the fail-closed value for a status that cannot be interpreted
 * (for example a persisted name written by a newer or corrupt build): the
 * message may or may not have reached the peer, so it must never enable a
 * verbatim resend. It is appended last; statuses are persisted by name
 * (`VoipMessageRecordMapper`), so declaration order carries no storage
 * meaning, but existing entries keep their order.
 */
enum class VoipMessageStatus {
    QUEUED,
    SENDING,
    SENT,
    DELIVERED,
    FAILED,
    REJECTED,
    RECEIVED,
    UNKNOWN
}

data class VoipMessage(
    val id: String,
    val threadKey: String,
    val accountId: String,
    val remoteAddress: String,
    val remoteDisplayName: String,
    val body: String,
    val direction: VoipMessageDirection,
    val status: VoipMessageStatus,
    val transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
    val timestampMs: Long = System.currentTimeMillis(),
    val isRead: Boolean = direction == VoipMessageDirection.OUTGOING,
    val errorDetail: String = ""
)

/** Identity and raw outcome of a send, independent of the current preview. */
data class SendOutcomeRecord(
    val id: String,
    val status: VoipMessageStatus,
    val transport: VoipMessageTransport,
)

data class VoipConversation(
    val threadKey: String,
    val accountId: String,
    val remoteAddress: String,
    val remoteDisplayName: String,
    val lastMessagePreview: String,
    val lastTimestampMs: Long,
    val unreadCount: Int,
    val transport: VoipMessageTransport,
    /**
     * ID of the latest-inserted row behind [lastMessagePreview] (#609 merged
     * ordering identity; carrier rows carry `carrier:<providerId>` / MMS
     * external ids). Null only for stub conversations with no such row
     * (MMS registry stubs), which fall back to [threadKey] as identity.
     */
    val lastMessageId: String? = null,
    /** Transport status of the same message as [lastMessagePreview]. */
    val lastMessageStatus: VoipMessageStatus = VoipMessageStatus.UNKNOWN,
    /** Direction of the latest-inserted row; INCOMING until known otherwise. */
    val lastMessageDirection: VoipMessageDirection = VoipMessageDirection.INCOMING,
    val earlierSend: SendOutcomeRecord? = null,
) {
    /** A real failure stays marked while newest, even after it has been opened. */
    fun unresolvedSend(): SendOutcomeRecord? {
        if (transport == VoipMessageTransport.CARRIER_SMS) return null
        if (earlierSend != null) return earlierSend.takeUnless { it.status == VoipMessageStatus.SENT }
        if (lastMessageId == null || lastMessageDirection != VoipMessageDirection.OUTGOING) return null
        return when (lastMessageStatus) {
            VoipMessageStatus.FAILED, VoipMessageStatus.REJECTED, VoipMessageStatus.UNKNOWN ->
                SendOutcomeRecord(lastMessageId, lastMessageStatus, transport)
            else -> null
        }
    }
}
