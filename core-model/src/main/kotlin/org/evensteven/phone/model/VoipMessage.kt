package org.evensteven.phone.model

/**
 * Transport mechanism for a VoIP text message.
 * - [SIP_SIMPLE]: Standard RFC 3428 SIP MESSAGE (works with Asterisk res_pjsip_messaging, FreeSWITCH, Kamailio, SIP-SMS gateways).
 * - [VOIP_SMS_GATEWAY]: Extensible provider transport for HTTP/API-backed VoIP SMS services.
 */
enum class VoipMessageTransport {
    SIP_SIMPLE,
    VOIP_SMS_GATEWAY
}

enum class VoipMessageDirection {
    INCOMING,
    OUTGOING
}

enum class VoipMessageStatus {
    QUEUED,
    SENDING,
    SENT,
    DELIVERED,
    FAILED,
    RECEIVED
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

data class VoipConversation(
    val threadKey: String,
    val accountId: String,
    val remoteAddress: String,
    val remoteDisplayName: String,
    val lastMessagePreview: String,
    val lastTimestampMs: Long,
    val unreadCount: Int,
    val transport: VoipMessageTransport
)
