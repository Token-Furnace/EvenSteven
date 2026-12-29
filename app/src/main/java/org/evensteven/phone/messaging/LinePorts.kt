package org.evensteven.phone.messaging

import org.evensteven.phone.model.SipAccount

/**
 * Which lines have a message source of their own, and which port each one
 * uses. A line may have a voip.ms token (sends), a relay (sends and receives)
 * and a webhook mailbox (receives), in any combination. [accounts] must name
 * every line that has at least one of them: a line left out is never fetched.
 */
class LinePorts(
    private val tokens: () -> Map<String, String>,
    private val relays: () -> Map<String, MessageRelayConfig>,
    private val topics: () -> Map<String, String>,
    private val didOf: (String) -> String,
    private val accountOf: (String) -> SipAccount?,
) {
    fun accounts(): Set<String> = tokens().keys + relays().keys + topics().keys

    /**
     * The mailbox of a line whose [portOf] is its relay, else null. Both are read: the relay may not
     * see what voip.ms posts to the mailbox. The same message has the same number at both
     * ([ProviderMessageIds]), so nothing is stored twice.
     */
    fun mailboxBesideRelay(id: String): ProviderMessagePort? {
        val account = accountOf(id)?.takeIf { it.enabled } ?: return null
        return if (relays()[id]?.isUsable == true) mailboxOf(account) else null
    }

    // A malformed stored topic leaves the other ports alone instead of failing the line.
    private fun mailboxOf(account: SipAccount): NtfyMailboxPort? = topics()[account.id]?.takeIf { it.isNotBlank() }
        ?.let { topic -> runCatching { NtfyMailboxPort(topic, lineNumber(didOf(account.id), account.cleanUser)) }.getOrNull() }

    fun portOf(id: String): ProviderMessagePort? {
        val account = accountOf(id)?.takeIf { it.enabled } ?: return null
        val token = tokens()[id]
        val relay = relays()[id]?.takeIf { it.isUsable }
        val did = didOf(id)
        val lineDidNorthAmerican = NanpNumber.digits(did) != null
        if (relay != null) {
            if (token == null) return RelayMessagePort(relay, lineDidNorthAmerican)
            val config = VoipMsDirectConfig(token, from = did)
            return VoipMsDualPort(config, VoipMsDirectPort(config), RelayMessagePort(relay, lineDidNorthAmerican))
        }
        val mailbox = mailboxOf(account)
        val tokenPort = token?.let { VoipMsDirectPort(VoipMsDirectConfig(it, from = did)) } ?: return mailbox
        return if (mailbox == null) tokenPort else MailboxCompositePort(tokenPort, mailbox)
    }

    companion object {
        /** The number that mailbox texts must be addressed to; [NanpNumber.digits] must accept it. */
        fun lineNumber(did: String, user: String): String = did.ifBlank { user }
    }
}
