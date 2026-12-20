package org.evensteven.phone.googlepush

import org.evensteven.phone.push.PushProviderAvailability
import org.evensteven.phone.push.PushProviderEvent
import org.evensteven.phone.push.PushProviderHost
import org.evensteven.phone.push.PushRuntimeState
import org.evensteven.phone.push.PushWakeCallbacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-routing contract for [GooglePushProvider] (checker fix on #670):
 * with a host wired, every entry point (deliver Wake/Message, onMessage,
 * testWake) takes the single session wake route exactly once and never
 * logs payload content; without a host it falls back to the standalone
 * callback path. No Firebase runtime is touched in these tests
 * (context is null and start() is never called).
 */
class GooglePushProviderTest {

    private class FakeHost : PushProviderHost {
        var wakes = 0
        var messages = 0
        override var state: PushRuntimeState = PushRuntimeState()
        override fun startOrUpdate() = Unit
        override fun stop() = Unit
        override fun deliverWake() {
            wakes++
        }
        override fun deliverMessage(payload: ByteArray) {
            messages++
        }
    }

    private class FakeCallbacks : PushWakeCallbacks {
        var sipStarts = 0
        var sipWakes = 0
        val logs = mutableListOf<String>()
        override fun onWakeSip() {
            sipWakes++
        }
        override fun onEndpointChanged(endpoint: String) = Unit
        override fun startSipService(): Boolean {
            sipStarts++
            return true
        }
        override fun log(category: String) {
            logs += category
        }
    }

    private val availableConfig = GooglePushConfig(
        applicationId = "1:000:android:abc",
        apiKey = "key",
        projectId = "proj",
        senderId = "000",
    )

    private fun provider(
        callbacks: FakeCallbacks = FakeCallbacks(),
        host: FakeHost? = null,
        config: GooglePushConfig = availableConfig,
        token: String = "",
    ) = GooglePushProvider(
        context = null,
        wakeCallbacks = callbacks,
        config = config,
        host = host,
        tokenReader = { token },
    )

    @Test
    fun deliverWakeRoutesThroughHostExactlyOnce() {
        val host = FakeHost()
        val callbacks = FakeCallbacks()
        val p = provider(callbacks, host)
        p.deliver(PushProviderEvent.Wake)
        assertEquals(1, host.wakes)
        assertEquals(0, host.messages)
        assertEquals(0, callbacks.sipStarts)
        assertEquals(0, callbacks.sipWakes)
        assertEquals(listOf("Google push wake received"), callbacks.logs)
    }

    @Test
    fun deliverMessageRoutesWakeOnlyThroughHostAndNeverLogsPayload() {
        val host = FakeHost()
        val callbacks = FakeCallbacks()
        val p = provider(callbacks, host)
        p.deliver(PushProviderEvent.Message("secret-bytes".toByteArray()))
        assertEquals(1, host.wakes)
        assertEquals("FCM payload must not enter decrypt/message semantics", 0, host.messages)
        assertTrue(callbacks.logs.none { it.contains("secret") })
    }

    @Test
    fun onMessageRoutesThroughHostAndNeverLogsData() {
        val host = FakeHost()
        val callbacks = FakeCallbacks()
        val p = provider(callbacks, host)
        p.onMessage(mapOf("secret-key" to "secret-value"))
        assertEquals(1, host.wakes)
        assertTrue(callbacks.logs.none { it.contains("secret") })
    }

    @Test
    fun withoutHostFallsBackToCallbacks() {
        val callbacks = FakeCallbacks()
        val p = provider(callbacks, host = null)
        p.deliver(PushProviderEvent.Wake)
        assertEquals(1, callbacks.sipStarts)
        assertEquals(1, callbacks.sipWakes)
    }

    @Test
    fun testWakeGatedOnAvailability() {
        val host = FakeHost()
        val callbacks = FakeCallbacks()
        val unavailable = provider(callbacks, host, config = GooglePushConfig())
        assertFalse(unavailable.testWake())
        assertEquals(0, host.wakes)

        val available = provider(callbacks, host)
        assertTrue(available.testWake())
        assertEquals(1, host.wakes)
    }

    @Test
    fun stateReflectsTokenViaReader() {
        val withToken = provider(token = "tok-1")
        assertEquals("Google push: token ready", withToken.state().statusDetail)
        val without = provider(token = "")
        assertEquals("Google push: stopped", without.state().statusDetail)
    }

    @Test
    fun stateDelegatesToHostWhenWired() {
        val host = FakeHost()
        host.state = PushRuntimeState(active = true, statusDetail = "session state")
        val p = provider(host = host)
        assertEquals(host.state, p.state())
    }

    @Test
    fun availabilityMapsHonestly() {
        assertEquals(
            PushProviderAvailability.NeedsConfiguration(
                "Google push: no Firebase configuration in this build"
            ),
            provider(config = GooglePushConfig()).availability(),
        )
        assertEquals(PushProviderAvailability.Available, provider().availability())
    }
}
