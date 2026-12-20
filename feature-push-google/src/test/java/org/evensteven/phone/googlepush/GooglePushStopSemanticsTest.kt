package org.evensteven.phone.googlepush

import org.evensteven.phone.push.PushProviderEvent
import org.evensteven.phone.push.PushProviderHost
import org.evensteven.phone.push.PushRuntimeState
import org.evensteven.phone.push.PushWakeCallbacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Stop / opt-out / switch semantics for [GooglePushProvider] (#670 stop
 * finding): a stopped provider is inert on every entry point even when
 * called directly or still reachable through [GooglePushHostRegistry];
 * token refresh while stopped stores silently and never wakes; the
 * registry switch keeps the old route on failure and leaves exactly one
 * live provider on success. Fake host/callbacks only, no Firebase runtime
 * (context stays null, start() is never given a context).
 */
class GooglePushStopSemanticsTest {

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
        var endpointChanges = 0
        val logs = mutableListOf<String>()
        override fun onWakeSip() {
            sipWakes++
        }
        override fun onEndpointChanged(endpoint: String) {
            endpointChanges++
        }
        override fun startSipService(): Boolean {
            sipStarts++
            return true
        }
        override fun log(category: String) {
            logs += category
        }
    }

    /** Host whose [deliverWake] blocks until [release] opens, so a wake can be pinned in flight. */
    private class BlockingHost(
        private val enter: CountDownLatch,
        private val release: CountDownLatch,
    ) : PushProviderHost {
        @Volatile
        var wakes = 0
        override var state: PushRuntimeState = PushRuntimeState()
        override fun startOrUpdate() = Unit
        override fun stop() = Unit
        override fun deliverWake() {
            enter.countDown()
            release.await()
            wakes++
        }
        override fun deliverMessage(payload: ByteArray) = Unit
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
        written: MutableList<String> = mutableListOf(),
    ) = GooglePushProvider(
        context = null,
        wakeCallbacks = callbacks,
        config = config,
        host = host,
        tokenWriter = { written += it },
    )

    /**
     * A provider whose start fails: it registers itself first (the slot then
     * holds it when [start] throws, exactly like a production start that
     * fails after registering) by overriding the [GooglePushProvider.initializeFirebaseApp]
     * seam to throw. The switch failure catch must roll it back.
     */
    private class ThrowingStartProvider(
        callbacks: FakeCallbacks,
        host: FakeHost? = null,
        config: GooglePushConfig,
    ) : GooglePushProvider(
        context = null,
        wakeCallbacks = callbacks,
        config = config,
        host = host,
    ) {
        override fun initializeFirebaseApp(): Boolean =
            throw IllegalStateException("injected start failure")

        override fun start() {
            GooglePushHostRegistry.register(this)
            initializeFirebaseApp()
        }
    }

    @Test
    fun stoppedProvider_deliverOnMessageTestWakeProduceZeroWakes() {
        val host = FakeHost()
        val callbacks = FakeCallbacks()
        val p = provider(callbacks, host)
        p.stop()
        p.deliver(PushProviderEvent.Wake)
        p.deliver(PushProviderEvent.Message("secret".toByteArray()))
        p.onMessage(mapOf("k" to "v"))
        assertFalse(p.testWake())
        assertEquals(0, host.wakes)
        assertEquals(0, host.messages)
        assertEquals(0, callbacks.sipStarts)
        assertEquals(0, callbacks.sipWakes)
        assertTrue(callbacks.logs.none { it.contains("wake") })
    }

    @Test
    fun stoppedProvider_registryHostPathProducesZeroWakes() {
        val host = FakeHost()
        val callbacks = FakeCallbacks()
        val p = provider(callbacks, host)
        p.stop()
        GooglePushHostRegistry.register(p)
        try {
            GooglePushHostRegistry.current()?.onMessage(mapOf("k" to "v"))
            GooglePushHostRegistry.current()?.onNewToken("refreshed-token")
        } finally {
            GooglePushHostRegistry.clear()
        }
        assertEquals(0, host.wakes)
        assertEquals(0, callbacks.sipStarts)
        assertEquals(0, callbacks.sipWakes)
        assertEquals(0, callbacks.endpointChanges)
        assertTrue(callbacks.logs.none { it.contains("wake") })
        assertTrue(callbacks.logs.none { it.contains("token ready") })
    }

    @Test
    fun tokenRefreshWhileStopped_storesSilentlyWithoutWaking() {
        val callbacks = FakeCallbacks()
        val written = mutableListOf<String>()
        val p = provider(callbacks, written = written)
        p.stop()
        p.onNewToken("new-token")
        assertEquals(listOf("new-token"), written)
        assertEquals(0, callbacks.sipStarts)
        assertEquals(0, callbacks.sipWakes)
        assertEquals(0, callbacks.endpointChanges)
        assertTrue(callbacks.logs.none { it.contains("ready") })
        assertTrue(callbacks.logs.none { it.contains("wake") })

        // control: while live the refresh still needs a context to store
        val live = provider(callbacks, written = written)
        live.onNewToken("live-token")
        assertTrue(callbacks.logs.any { it == "Google push: token dropped (no context)" })
        assertEquals(listOf("new-token"), written)
        assertEquals(0, callbacks.sipStarts)
    }

    @Test
    fun switchFailure_keepsOldWaking() {
        val host = FakeHost()
        val callbacks = FakeCallbacks()
        val old = provider(callbacks, host)
        val broken = provider(callbacks, host, config = GooglePushConfig())
        GooglePushHostRegistry.register(old)
        try {
            assertFalse(GooglePushHostRegistry.switchProvider(old, broken))
            assertTrue(GooglePushHostRegistry.current() === old)
            // old route still wakes on every entry point
            assertTrue(old.testWake())
            assertEquals(1, host.wakes)
            old.deliver(PushProviderEvent.Wake)
            assertEquals(2, host.wakes)
            GooglePushHostRegistry.current()?.onMessage(mapOf("k" to "v"))
            assertEquals(3, host.wakes)
            assertFalse(broken.testWake())
        } finally {
            GooglePushHostRegistry.clear()
        }
    }

    @Test
    fun switchSuccess_oldInertNewWakesExactlyOncePerEvent() {
        val oldHost = FakeHost()
        val newHost = FakeHost()
        val oldCallbacks = FakeCallbacks()
        val newCallbacks = FakeCallbacks()
        val old = provider(oldCallbacks, oldHost)
        val new = provider(newCallbacks, newHost)
        GooglePushHostRegistry.register(old)
        try {
            assertTrue(GooglePushHostRegistry.switchProvider(old, new))
            assertTrue(GooglePushHostRegistry.current() === new)
            // old provider is inert everywhere, even called directly
            old.deliver(PushProviderEvent.Wake)
            old.onMessage(mapOf("k" to "v"))
            assertFalse(old.testWake())
            assertEquals(0, oldHost.wakes)
            assertEquals(0, oldCallbacks.sipStarts)
            // new provider wakes exactly once per event, through every entry point
            new.deliver(PushProviderEvent.Wake)
            assertEquals(1, newHost.wakes)
            new.onMessage(mapOf("k" to "v"))
            assertEquals(2, newHost.wakes)
            GooglePushHostRegistry.current()?.onMessage(mapOf("k" to "v"))
            assertEquals(3, newHost.wakes)
            assertTrue(new.testWake())
            assertEquals(4, newHost.wakes)
            assertEquals(0, newHost.messages)
            assertEquals(0, newCallbacks.sipStarts)
            assertEquals(0, newCallbacks.sipWakes)
        } finally {
            GooglePushHostRegistry.clear()
        }
    }

    @Test
    fun directStopOfSlottedProviderClearsSlot() {
        val host = FakeHost()
        val p = provider(FakeCallbacks(), host)
        GooglePushHostRegistry.register(p)
        p.stop()
        assertTrue(GooglePushHostRegistry.current() == null)
        GooglePushHostRegistry.clear()
    }

    @Test
    fun selfSwitchAvailableProviderIsANoopThatKeepsWaking() {
        val host = FakeHost()
        val callbacks = FakeCallbacks()
        val p = provider(callbacks, host)
        GooglePushHostRegistry.register(p)
        try {
            assertTrue(GooglePushHostRegistry.switchProvider(p, p))
            assertTrue(GooglePushHostRegistry.current() === p)
            p.deliver(PushProviderEvent.Wake)
            assertEquals(1, host.wakes)
        } finally {
            GooglePushHostRegistry.clear()
        }
    }

    @Test
    fun selfSwitchUnavailableProviderFailsWithoutTouchingSlot() {
        val host = FakeHost()
        val broken = provider(FakeCallbacks(), host, config = GooglePushConfig())
        assertFalse(GooglePushHostRegistry.switchProvider(broken, broken))
        assertTrue(GooglePushHostRegistry.current() == null)
    }

    @Test
    fun selfSwitchThrowingStartReturnsFalse() {
        // A throwing start() on self-switch must surface as false, never
        // propagate, and leave nothing slotted behind.
        val host = FakeHost()
        val p = ThrowingStartProvider(FakeCallbacks(), host, availableConfig)
        assertFalse(GooglePushHostRegistry.switchProvider(p, p))
        assertTrue(GooglePushHostRegistry.current() == null)
        assertEquals(0, host.wakes)
    }

    @Test
    fun switchWithNullOldStopsTheSlotHolderGhost() {
        val ghostHost = FakeHost()
        val ghost = provider(FakeCallbacks(), ghostHost)
        val newHost = FakeHost()
        val newCallbacks = FakeCallbacks()
        val new = provider(newCallbacks, newHost)
        GooglePushHostRegistry.register(ghost)
        try {
            assertTrue(GooglePushHostRegistry.switchProvider(null, new))
            assertTrue(GooglePushHostRegistry.current() === new)
            ghost.deliver(PushProviderEvent.Wake)
            ghost.onMessage(mapOf("k" to "v"))
            assertFalse(ghost.testWake())
            assertEquals(0, ghostHost.wakes)
            new.deliver(PushProviderEvent.Wake)
            assertEquals(1, newHost.wakes)
        } finally {
            GooglePushHostRegistry.clear()
        }
    }

    @Test
    fun restartAfterStopInHostlessEmbeddingStaysInert() {
        // Host-less (null-context) start() cannot proceed, so it must not
        // clear the stopped/opt-out state: a failed start never resurrects
        // wake eligibility. Production re-arm goes through start() with a
        // real context, which clears `stopped` before initializing Firebase.
        val host = FakeHost()
        val callbacks = FakeCallbacks()
        val p = provider(callbacks, host)
        p.stop()
        p.deliver(PushProviderEvent.Wake)
        assertEquals(0, host.wakes)
        p.start()
        p.deliver(PushProviderEvent.Wake)
        assertEquals(0, host.wakes)
        assertFalse(p.testWake())
        assertEquals(0, host.wakes)
    }

    @Test
    fun selfSwitchStoppedProviderFailsHonestly() {
        // ccpump defect on #670: availability alone used to report success
        // for a stopped instance that cannot wake and holds no slot.
        val host = FakeHost()
        val p = provider(FakeCallbacks(), host)
        GooglePushHostRegistry.register(p)
        try {
            p.stop()
            assertFalse(GooglePushHostRegistry.switchProvider(p, p))
            assertTrue(GooglePushHostRegistry.current() == null)
            p.deliver(PushProviderEvent.Wake)
            assertEquals(0, host.wakes)
        } finally {
            GooglePushHostRegistry.clear()
        }
    }

    @Test
    fun selfSwitchNeverRegisteredProviderFailsWithoutContext() {
        val host = FakeHost()
        val p = provider(FakeCallbacks(), host)
        assertFalse(GooglePushHostRegistry.switchProvider(p, p))
        assertTrue(GooglePushHostRegistry.current() == null)
        assertEquals(0, host.wakes)
    }

    @Test
    fun switchFailureWithThrowingStart_keepsOldWakingAndNewInert() {
        val oldHost = FakeHost()
        val newHost = FakeHost()
        val oldCallbacks = FakeCallbacks()
        val newCallbacks = FakeCallbacks()
        val old = provider(oldCallbacks, oldHost)
        val throwing = ThrowingStartProvider(newCallbacks, newHost, availableConfig)
        GooglePushHostRegistry.register(old)
        try {
            assertFalse(GooglePushHostRegistry.switchProvider(old, throwing))
            // failure-safe: the old route keeps the slot and keeps waking
            assertTrue(GooglePushHostRegistry.current() === old)
            assertTrue(old.testWake())
            assertEquals(1, oldHost.wakes)
            old.deliver(PushProviderEvent.Wake)
            assertEquals(2, oldHost.wakes)
            GooglePushHostRegistry.current()?.onMessage(mapOf("k" to "v"))
            assertEquals(3, oldHost.wakes)
            // the failed new is rolled back: inert on every entry point,
            // never a duplicate wake source
            assertFalse(throwing.testWake())
            throwing.deliver(PushProviderEvent.Wake)
            throwing.onMessage(mapOf("k" to "v"))
            assertEquals(0, newHost.wakes)
            assertEquals(0, newCallbacks.sipStarts)
        } finally {
            GooglePushHostRegistry.clear()
        }
    }

    @Test
    fun failedSwitchWhenNewAlreadyOwnedSlot_leavesSlotEmptyAndNewInert() {
        val oldHost = FakeHost()
        val newHost = FakeHost()
        val old = provider(FakeCallbacks(), oldHost)
        val new = ThrowingStartProvider(FakeCallbacks(), newHost, availableConfig)
        GooglePushHostRegistry.register(new)
        try {
            assertFalse(GooglePushHostRegistry.switchProvider(old, new))
            // the failed new stopped itself in the catch: the slot it owned
            // is left empty, never re-slotted to the inert provider
            assertTrue(GooglePushHostRegistry.current() == null)
            assertFalse(new.testWake())
            new.deliver(PushProviderEvent.Wake)
            new.onMessage(mapOf("k" to "v"))
            assertEquals(0, newHost.wakes)
            // failure-safe: the old route keeps waking when called directly
            assertTrue(old.testWake())
            assertEquals(1, oldHost.wakes)
        } finally {
            GooglePushHostRegistry.clear()
        }
    }

    @Test
    fun stopDoesNotReturnWhileWakeInFlight() {
        val enter = CountDownLatch(1)
        val release = CountDownLatch(1)
        val host = BlockingHost(enter, release)
        val callbacks = FakeCallbacks()
        val p = GooglePushProvider(
            context = null,
            wakeCallbacks = callbacks,
            config = availableConfig,
            host = host,
        )
        GooglePushHostRegistry.register(p)
        val deliverThread = Thread { p.deliver(PushProviderEvent.Wake) }
        val stopThread = Thread { p.stop() }
        try {
            deliverThread.start()
            assertTrue(enter.await(5, TimeUnit.SECONDS))
            stopThread.start()
            Thread.sleep(300)
            assertTrue(
                "stop() must not return while the wake is still in flight",
                stopThread.isAlive,
            )
            release.countDown()
            deliverThread.join(5000)
            stopThread.join(5000)
            assertFalse(deliverThread.isAlive)
            assertFalse(stopThread.isAlive)
            assertEquals(1, host.wakes)
            assertTrue(GooglePushHostRegistry.current() == null)
            // once stop() returned the provider is inert on every entry point
            p.deliver(PushProviderEvent.Wake)
            p.onMessage(mapOf("k" to "v"))
            assertFalse(p.testWake())
            assertEquals(1, host.wakes)
            assertEquals(0, callbacks.sipStarts)
            assertEquals(0, callbacks.sipWakes)
        } finally {
            release.countDown()
            GooglePushHostRegistry.clear()
            deliverThread.join(100)
            stopThread.join(100)
        }
    }
}
