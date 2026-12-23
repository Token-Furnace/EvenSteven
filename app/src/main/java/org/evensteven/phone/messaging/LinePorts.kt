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

    fun portOf(id: String): ProviderMessagePort? {
        val account = accountOf(id)?.takeIf { it.enabled } ?: return null
        val token = tokens()[id]
        val relay = relays()[id]?.takeIf { it.isUsable }
        val did = didOf(id)
        if (relay != null) {
            if (token == null) return RelayMessagePort(relay)
            val config = VoipMsDirectConfig(token, from = did)
            return VoipMsDualPort(config, VoipMsDirectPort(config), RelayMessagePort(relay))
        }
        // A malformed stored topic leaves the token port alone instead of failing the line.
        val mailbox = topics()[id]?.takeIf { it.isNotBlank() }
            ?.let { topic -> runCatching { NtfyMailboxPort(topic, did.ifBlank { account.cleanUser }) }.getOrNull() }
        val tokenPort = token?.let { VoipMsDirectPort(VoipMsDirectConfig(it, from = did)) } ?: return mailbox
        return if (mailbox == null) tokenPort else MailboxCompositePort(tokenPort, mailbox)
    }
}
