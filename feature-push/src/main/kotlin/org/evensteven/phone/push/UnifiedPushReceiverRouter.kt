package org.evensteven.phone.push

import java.nio.charset.StandardCharsets

/**
 * What one UnifiedPush broadcast means after parsing.
 *
 * [NewEndpoint], [RegistrationFailed] and [Unregistered] carry the token the
 * distributor sent; [Message] carries the already-selected payload bytes;
 * [Ignored] is the explicit no-op (unknown action, blank endpoint, missing
 * host, token mismatch).
 */
sealed interface UnifiedPushRoute {
    data class NewEndpoint(val token: String, val endpoint: String) : UnifiedPushRoute
    data class RegistrationFailed(val token: String) : UnifiedPushRoute
    data class Unregistered(val token: String) : UnifiedPushRoute
    class Message(val payload: ByteArray, val token: String? = null) : UnifiedPushRoute
    data object Ignored : UnifiedPushRoute
}

/**
 * Pure UnifiedPush broadcast routing, extracted from the Android receiver.
 *
 * [decide] mirrors the receiver's historical behaviour exactly:
 * - NEW_ENDPOINT is trimmed and forwarded only when non-blank;
 * - REGISTRATION_FAILED and UNREGISTERED are forwarded as-is;
 * - MESSAGE prefers non-empty `bytesMessage` over the UTF-8 `message` string
 *   and wakes only when [PushWakeDecision] says to;
 * - anything else is ignored.
 *
 * Token filtering matches the notification manager it replaces: a non-blank
 * token must equal the device token, a blank one is accepted, and MESSAGE
 * payloads are not token-checked (the endpoint is the secret there).
 *
 * [expectedToken] is a supplier, not a value, so callers that persist the
 * token lazily keep the exact old side-effect order: it is only read for a
 * non-blank NEW_ENDPOINT and for REGISTRATION_FAILED/UNREGISTERED.
 */
object UnifiedPushReceiverRouter {

    fun decide(
        action: String?,
        token: String,
        endpoint: String?,
        bytes: ByteArray?,
        message: String?,
        expectedToken: () -> String,
    ): UnifiedPushRoute = when (action) {
        UnifiedPushConstants.ACTION_NEW_ENDPOINT -> {
            val trimmed = endpoint.orEmpty().trim()
            if (trimmed.isEmpty() || !tokenAccepted(token, expectedToken())) {
                UnifiedPushRoute.Ignored
            } else {
                UnifiedPushRoute.NewEndpoint(token, trimmed)
            }
        }

        UnifiedPushConstants.ACTION_REGISTRATION_FAILED ->
            if (tokenAccepted(token, expectedToken())) {
                UnifiedPushRoute.RegistrationFailed(token)
            } else {
                UnifiedPushRoute.Ignored
            }

        UnifiedPushConstants.ACTION_UNREGISTERED ->
            if (tokenAccepted(token, expectedToken())) {
                UnifiedPushRoute.Unregistered(token)
            } else {
                UnifiedPushRoute.Ignored
            }

        UnifiedPushConstants.ACTION_MESSAGE -> {
            val payload = bytes?.takeIf { it.isNotEmpty() }
                ?: message.orEmpty().toByteArray(StandardCharsets.UTF_8)
            when (PushWakeDecision.decide(action = action)) {
                PushWakeDecision.WAKE_CALL,
                PushWakeDecision.WAKE_MESSAGE -> UnifiedPushRoute.Message(payload, token)

                PushWakeDecision.IGNORE -> UnifiedPushRoute.Ignored
            }
        }

        else -> UnifiedPushRoute.Ignored
    }

    /** Applies [route] to [host]; a missing host is a no-op. */
    fun deliver(route: UnifiedPushRoute, host: PushHost?) {
        if (host == null) return
        when (route) {
            is UnifiedPushRoute.NewEndpoint -> host.onNewEndpoint(route.token, route.endpoint)
            is UnifiedPushRoute.RegistrationFailed -> host.onRegistrationFailed(route.token)
            is UnifiedPushRoute.Unregistered -> host.onUnregistered(route.token)
            is UnifiedPushRoute.Message -> host.onMessage(route.token, route.payload)
            UnifiedPushRoute.Ignored -> Unit
        }
    }

    /** [decide] plus [deliver], the shape the receiver adapter uses. */
    fun route(
        action: String?,
        token: String,
        endpoint: String?,
        bytes: ByteArray?,
        message: String?,
        expectedToken: () -> String,
        host: PushHost?,
    ): UnifiedPushRoute = decide(action, token, endpoint, bytes, message, expectedToken)
        .also { deliver(it, host) }

    private fun tokenAccepted(token: String, expected: String): Boolean =
        token.isBlank() || token == expected
}
