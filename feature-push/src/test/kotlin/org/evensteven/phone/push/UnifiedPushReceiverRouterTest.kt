package org.evensteven.phone.push

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class UnifiedPushReceiverRouterTest {

    private class RecordingHost : PushHost {
        val calls = mutableListOf<String>()
        var endpoint: String? = null
        var token: String? = null
        var payload: ByteArray? = null

        override fun onNewEndpoint(token: String, endpoint: String) {
            calls += "endpoint"
            this.token = token
            this.endpoint = endpoint
        }

        override fun onRegistrationFailed(token: String) {
            calls += "registrationFailed"
            this.token = token
        }

        override fun onUnregistered(token: String) {
            calls += "unregistered"
            this.token = token
        }

        override fun onMessage(payload: ByteArray) {
            calls += "message"
            this.payload = payload
        }
    }

    private val deviceToken = "device-token"
    private var tokenReads = 0
    private val host = RecordingHost()

    private fun expectedToken(): String {
        tokenReads++
        return deviceToken
    }

    private fun decide(
        action: String?,
        token: String = deviceToken,
        endpoint: String? = null,
        bytes: ByteArray? = null,
        message: String? = null,
    ) = UnifiedPushReceiverRouter.decide(action, token, endpoint, bytes, message, ::expectedToken)

    private fun route(
        action: String?,
        token: String = deviceToken,
        endpoint: String? = null,
        bytes: ByteArray? = null,
        message: String? = null,
        host: PushHost? = this.host,
    ) = UnifiedPushReceiverRouter.route(action, token, endpoint, bytes, message, ::expectedToken, host)

    @Test
    fun newEndpoint_isTrimmedAndForwarded() {
        val route = route(
            UnifiedPushConstants.ACTION_NEW_ENDPOINT,
            endpoint = "  https://ntfy.example.com/upAbC?up=1 \n",
        )
        assertEquals(UnifiedPushRoute.NewEndpoint(deviceToken, "https://ntfy.example.com/upAbC?up=1"), route)
        assertEquals(listOf("endpoint"), host.calls)
        assertEquals(deviceToken, host.token)
        assertEquals("https://ntfy.example.com/upAbC?up=1", host.endpoint)
    }

    @Test
    fun blankEndpoint_isIgnoredWithoutReadingToken() {
        val route = route(UnifiedPushConstants.ACTION_NEW_ENDPOINT, endpoint = "   ")
        assertEquals(UnifiedPushRoute.Ignored, route)
        assertEquals(emptyList<String>(), host.calls)
        assertEquals(0, tokenReads)
    }

    @Test
    fun missingEndpoint_isIgnored() {
        assertEquals(UnifiedPushRoute.Ignored, decide(UnifiedPushConstants.ACTION_NEW_ENDPOINT))
        assertEquals(emptyList<String>(), host.calls)
    }

    @Test
    fun registrationFailed_isForwarded() {
        val route = route(UnifiedPushConstants.ACTION_REGISTRATION_FAILED)
        assertEquals(UnifiedPushRoute.RegistrationFailed(deviceToken), route)
        assertEquals(listOf("registrationFailed"), host.calls)
    }

    @Test
    fun unregistered_isForwarded() {
        val route = route(UnifiedPushConstants.ACTION_UNREGISTERED)
        assertEquals(UnifiedPushRoute.Unregistered(deviceToken), route)
        assertEquals(listOf("unregistered"), host.calls)
    }

    @Test
    fun tokenMismatch_isDroppedForLifecycleActions() {
        for (action in listOf(
            UnifiedPushConstants.ACTION_NEW_ENDPOINT,
            UnifiedPushConstants.ACTION_REGISTRATION_FAILED,
            UnifiedPushConstants.ACTION_UNREGISTERED,
        )) {
            tokenReads = 0
            val route = route(action, token = "other-token", endpoint = "https://ntfy.example.com/up")
            assertEquals(UnifiedPushRoute.Ignored, route)
            assertEquals(1, tokenReads)
        }
        assertEquals(emptyList<String>(), host.calls)
    }

    @Test
    fun blankToken_isAcceptedForLifecycleActions() {
        val route = route(
            UnifiedPushConstants.ACTION_NEW_ENDPOINT,
            token = "",
            endpoint = "https://ntfy.example.com/up",
        )
        assertEquals(UnifiedPushRoute.NewEndpoint("", "https://ntfy.example.com/up"), route)
        assertEquals(listOf("endpoint"), host.calls)
    }

    @Test
    fun message_prefersNonEmptyBytesOverString() {
        val bytes = byteArrayOf(1, 2, 3)
        val route = route(
            UnifiedPushConstants.ACTION_MESSAGE,
            bytes = bytes,
            message = "text payload",
        )
        assertTrue(route is UnifiedPushRoute.Message)
        assertArrayEquals(bytes, (route as UnifiedPushRoute.Message).payload)
        assertArrayEquals(bytes, host.payload)
    }

    @Test
    fun message_fallsBackToUtf8StringWhenBytesMissing() {
        val route = route(UnifiedPushConstants.ACTION_MESSAGE, message = "héllo")
        assertTrue(route is UnifiedPushRoute.Message)
        assertArrayEquals("héllo".toByteArray(StandardCharsets.UTF_8), (route as UnifiedPushRoute.Message).payload)
    }

    @Test
    fun message_fallsBackToUtf8StringWhenBytesEmpty() {
        val route = route(
            UnifiedPushConstants.ACTION_MESSAGE,
            bytes = ByteArray(0),
            message = "text payload",
        )
        assertTrue(route is UnifiedPushRoute.Message)
        assertArrayEquals(
            "text payload".toByteArray(StandardCharsets.UTF_8),
            (route as UnifiedPushRoute.Message).payload,
        )
    }

    @Test
    fun message_withoutAnyExtras_forwardsEmptyPayload() {
        val route = route(UnifiedPushConstants.ACTION_MESSAGE)
        assertTrue(route is UnifiedPushRoute.Message)
        assertArrayEquals(ByteArray(0), (route as UnifiedPushRoute.Message).payload)
    }

    @Test
    fun message_isNotTokenChecked() {
        // Historical behaviour: the MESSAGE path never compares the token.
        val route = route(
            UnifiedPushConstants.ACTION_MESSAGE,
            token = "other-token",
            bytes = byteArrayOf(9),
        )
        assertTrue(route is UnifiedPushRoute.Message)
        assertEquals(listOf("message"), host.calls)
    }

    @Test
    fun unknownOrMissingAction_isIgnored() {
        assertEquals(UnifiedPushRoute.Ignored, route("org.example.UNKNOWN"))
        assertEquals(UnifiedPushRoute.Ignored, route(null))
        assertEquals(emptyList<String>(), host.calls)
    }

    @Test
    fun missingHost_isIgnored() {
        val route = route(
            UnifiedPushConstants.ACTION_MESSAGE,
            bytes = byteArrayOf(1),
            host = null,
        )
        assertTrue(route is UnifiedPushRoute.Message)
        UnifiedPushReceiverRouter.deliver(UnifiedPushRoute.RegistrationFailed(deviceToken), host = null)
        assertNull(host.payload)
    }
}
