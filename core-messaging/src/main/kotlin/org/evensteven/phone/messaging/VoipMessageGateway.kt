package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageTransport

/**
 * Result of sending a VoIP text message through either SIP SIMPLE (RFC 3428) or a VoIP SMS gateway.
 */
sealed class VoipMessageSendResult {
    data class Dispatched(val externalMessageId: String, val threadKey: String = "") : VoipMessageSendResult()
    /**
     * [mayHaveLeft]: no proof that nothing was sent, so the text must not be offered for a resend.
     * [storedInThread]: the thread has a row with the text and this outcome.
     */
    data class Failed(
        val reason: String,
        val mayHaveLeft: Boolean = false,
        val storedInThread: Boolean = false,
    ) : VoipMessageSendResult()
}

/**
 * Minimal, Android-free identity of an explicitly selected cellular subscription.
 * Only the subscription id and its SIM slot are represented; no Android types or
 * picker labels can stand in for a real subscription identity.
 */
data class SubscriptionRef(
    val subscriptionId: Int,
    val slotIndex: Int,
)

/**
 * Pure outcome of binding a send request to a subscription before dispatch.
 * Reasons are fixed category strings and never contain account or recipient data.
 */
sealed class SubscriptionBindingDecision {
    data class Dispatch(val subscription: SubscriptionRef) : SubscriptionBindingDecision()
    data class Failed(val reason: String) : SubscriptionBindingDecision()
}

/**
 * Pure pre-dispatch decision helper for the outgoing gateway binding seam.
 */
object VoipMessageGatewayBinding {
    const val REASON_SUBSCRIPTION_UNRESOLVED = "subscription_unresolved"
    const val REASON_SUBSCRIPTION_RESOLVER_ERROR = "subscription_resolver_error"

    fun decide(
        accountId: String,
        recipient: String,
        resolver: (accountId: String, recipient: String) -> SubscriptionRef?,
    ): SubscriptionBindingDecision {
        val resolved = try {
            resolver(accountId, recipient)
        } catch (_: Exception) {
            return SubscriptionBindingDecision.Failed(REASON_SUBSCRIPTION_RESOLVER_ERROR)
        }
        return if (resolved == null) {
            SubscriptionBindingDecision.Failed(REASON_SUBSCRIPTION_UNRESOLVED)
        } else {
            SubscriptionBindingDecision.Dispatch(resolved)
        }
    }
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

    /**
     * Subscription resolver seam for the bound send entry point. The default
     * resolver returns null for every request so an unconfigured adapter fails
     * closed rather than guessing a SIM or falling back to SIP.
     *
     * Ready-only in this slice: the existing carrier dispatch FSM does not yet
     * accept a [SubscriptionRef], so no FSM types or transitions are changed.
     */
    val subscriptionResolver: (accountId: String, recipient: String) -> SubscriptionRef?
        get() = { _, _ -> null }

    fun sendMessage(
        accountId: String,
        recipient: String,
        body: String
    ): VoipMessageSendResult

    /**
     * Subscription-bound send entry point. Resolves a subscription before
     * dispatch; unresolved or throwing resolvers fail closed with a category-only
     * reason and never call [sendMessage]. A resolved binding delegates to
     * [sendMessage] with the original arguments unchanged.
     *
     * Existing callers that invoke [sendMessage] directly keep their current
     * behavior exactly; no production resolver wiring is added here.
     */
    fun sendMessageWithSubscription(
        accountId: String,
        recipient: String,
        body: String,
    ): VoipMessageSendResult =
        when (val decision = VoipMessageGatewayBinding.decide(accountId, recipient, subscriptionResolver)) {
            is SubscriptionBindingDecision.Failed -> VoipMessageSendResult.Failed(decision.reason)
            is SubscriptionBindingDecision.Dispatch -> sendMessage(accountId, recipient, body)
        }
}
