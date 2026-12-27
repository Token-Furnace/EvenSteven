package org.evensteven.phone.messaging

import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.model.PeerIdentity
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessageTransport

/**
 * [PeerIdentity] for texts (#1489). Only a SIP MESSAGE carries a name the far
 * end chose; SIM, MMS and provider (voip.ms) rows hold the number or our own
 * words in their display name. `contactOf` answers the saved name or null.
 */
object TextPeer {
    private const val GROUP = ";"
    private const val STUB_GROUP = ", "
    private val PHONE = Regex("[+0-9 ().\\-]+")

    fun members(address: String, separator: String = GROUP): List<String> =
        address.split(separator).map(String::trim).filter(String::isNotEmpty)

    /** A phone-number user shows as the number, any other SIP address in full. */
    fun number(address: String): String {
        val bare = address.removePrefix("sip:")
        val user = bare.substringBefore('@')
        return if (PHONE.matches(user)) user else bare
    }

    /** One SIP or provider peer. */
    fun of(contactOf: (String) -> String?, address: String, sentName: String?): PeerIdentity {
        val contact = contactOf(address)
        // Against the whole address first: an unnamed text is stored with it as its name.
        val bare = address.removePrefix("sip:")
        val own = sentName?.takeUnless { it.removePrefix("sip:").equals(bare, ignoreCase = true) }
        val sent = PeerIdentity.of(contact, own, bare).sentName
        return PeerIdentity.of(contact, sent, number(address))
    }

    /** A group keeps its naming; each saved member reads as the saved name. */
    fun group(contactOf: (String) -> String?, joined: String, separator: String = GROUP): String {
        val members = members(joined, separator)
        val names = members.map(contactOf)
        if (names.all { it == null }) return joined
        return members.indices.joinToString(separator) { names[it] ?: members[it] }
    }

    /** The "number: text" prefix of a group picture message, with the member's saved name. */
    fun groupBody(contactOf: (String) -> String?, address: String, body: String): String {
        val members = members(address)
        if (members.size < 2) return body
        val from = members.firstOrNull { body.startsWith("$it: ") } ?: return body
        val name = contactOf(from) ?: return body
        return name + body.substring(from.length)
    }

    fun of(contactOf: (String) -> String?, conversation: VoipConversation): PeerIdentity {
        val shown = conversation.remoteDisplayName
        val address = conversation.remoteAddress
        fun plain(title: String) = PeerIdentity(title, null, null)
        return when {
            conversation.threadKey == CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY -> plain(shown)
            conversation.transport == VoipMessageTransport.CARRIER_SMS -> plain(
                when {
                    conversation.threadKey.startsWith("mms:") -> group(contactOf, shown, STUB_GROUP)
                    GROUP in address -> group(contactOf, address)
                    else -> contactOf(address) ?: shown
                },
            )
            else -> {
                val sent = shown.takeIf { conversation.transport == VoipMessageTransport.SIP_SIMPLE }
                val peer = of(contactOf, address, sent)
                if (peer.title == null) plain(shown) else peer
            }
        }
    }

    /** Every address of [conversation] a contact name can be saved under. */
    fun addresses(conversation: VoipConversation): List<String> = when {
        conversation.threadKey == CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY -> listOf(conversation.remoteAddress)
        conversation.threadKey.startsWith("mms:") -> members(conversation.remoteDisplayName, STUB_GROUP)
        conversation.transport == VoipMessageTransport.CARRIER_SMS -> members(conversation.remoteAddress)
        else -> listOf(conversation.remoteAddress)
    }
}
