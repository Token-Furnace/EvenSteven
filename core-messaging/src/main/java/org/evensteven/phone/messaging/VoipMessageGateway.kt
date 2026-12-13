package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageTransport

/**
 * Result of sending a VoIP text message through either SIP SIMPLE (RFC 3428) or a VoIP SMS gateway.
 */
sealed class VoipMessageSendResult {
    data class Dispatched(val externalMessageId: String, val threadKey: String = "") : VoipMessageSendResult()
    data class Failed(val reason: String) : VoipMessageSendResult()
}

/**
 * Pluggable transport interface for VoIP messaging backends:
 * - Built-in Asterisk / PBX SIP MESSAGE (RFC 3428 via LinphoneEngine)
 * - Future VoIP SMS gateway adapters (e.g., VoIP.ms, Telnyx, BulkVS, custom webhook/REST)
 */
interface VoipMessageTransportAdapter {
    val transport: VoipMessageTransport
    val id: String

    fun canHandleAccount(accountId: String): Boolean

    fun sendMessage(
        accountId: String,
        recipient: String,
        body: String
    ): VoipMessageSendResult
}
