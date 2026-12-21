package org.evensteven.phone.push

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Semantics of the two [PushProvider] adapters, exercised with fakes: no
 * Android, no real distributor, no real SSE transport. The adapters must add
 * no wake logic of their own: every start/stop/wake goes through the
 * recorded [FakeHost], gated only by the persisted [PushMode] and by
 * [PushProvider.availability].
 */
class PushProviderAdaptersTest {

    /** Recording [PushProviderHost] with a mutable [state] knob. */
    private class FakeHost : PushProviderHost {
        override var state: PushRuntimeState = PushRuntimeState()

        var startOrUpdateCalls = 0
        var stopCalls = 0
        var deliverWakeCalls = 0
        val deliveredMessages = mutableListOf<ByteArray>()

        override fun startOrUpdate() {
            startOrUpdateCalls++
        }

        override fun stop() {
            stopCalls++
        }

        override fun deliverWake() {
            deliverWakeCalls++
        }

        override fun deliverMessage(payload: ByteArray) {
            deliveredMessages += payload
        }
    }

    /** Compact [PushSettingsProvider]: every member present, sane defaults. */
    private class FakeSettings : PushSettingsProvider {
        // Plain mutable test knobs; the contract properties read them so the
        // property setters do not clash with the interface's set* methods.
        var enabled = true
        var mode = PushMode.UNIFIED_PUSH
        var distributor = ""
        var endpoint = ""
        var serverUrl = "https://ntfy.example.com"
        var topic = "topic"
        var rfc8599 = false
        var webPushEncrypted = false
        var token = "device-token"
        var authToken = ""

        override val pushEnabled: Boolean get() = enabled
        override val pushMode: PushMode get() = mode
        override val pushDistributorPackage: String get() = distributor
        override val pushUnifiedEndpoint: String get() = endpoint
        override val pushNtfyServerUrl: String get() = serverUrl
        override val pushNtfyTopic: String get() = topic
        override val pushRfc8599Enabled: Boolean get() = rfc8599
        override val pushWebPushEncrypted: Boolean get() = webPushEncrypted

        override fun getOrCreateToken(): String = token
        override fun getNtfyAuthToken(): String = authToken
        override fun setNtfyAuthToken(token: String) {}

        override fun setPushDistributorPackage(packageName: String) {
            distributor = packageName
        }

        override fun setPushUnifiedEndpoint(endpoint: String) {
            this.endpoint = endpoint
        }

        override fun setPushNtfyTopic(topic: String) {
            this.topic = topic
        }
    }

    private class FakeUnifiedPushOps : PushUnifiedPushOps {
        var discovered = ""
        var discoverCalls = 0
        val registers = mutableListOf<Pair<String, String>>()
        val unregisters = mutableListOf<Pair<String, String>>()

        override fun discoverDistributorPackage(): String {
            discoverCalls++
            return discovered
        }

        override fun register(distributorPackage: String, token: String) {
            registers += distributorPackage to token
        }

        override fun unregister(distributorPackage: String, token: String) {
            unregisters += distributorPackage to token
        }
    }

    // JUnit creates a fresh test-class instance per test, so these fakes
    // start from the defaults above for every test.
    private val host = FakeHost()
    private val settings = FakeSettings()
    private val unifiedPushOps = FakeUnifiedPushOps()
    private val unifiedPushProvider = UnifiedPushProvider(host, settings, unifiedPushOps)
    private val directNtfyProvider = DirectNtfyProvider(host, settings)

    // -- UnifiedPushProvider: identity and availability ------------------

    @Test
    fun unifiedPushProvider_hasUnifiedPushIdentity() {
        assertEquals(PushProviderId.UNIFIED_PUSH, unifiedPushProvider.id)
        assertEquals(PushProviderKind.UNIFIED_PUSH, unifiedPushProvider.kind)
        assertEquals(PushProviderId.UNIFIED_PUSH, settings.mode.pushProviderId)
    }

    @Test
    fun unifiedPushProvider_noConfiguredOrDiscoveredDistributor_isUnavailableWithVisibleReason() {
        settings.distributor = ""
        unifiedPushOps.discovered = ""

        assertEquals(
            PushProviderAvailability.Unavailable(PushStatusText.NO_DISTRIBUTOR),
            unifiedPushProvider.availability(),
        )
    }

    @Test
    fun unifiedPushProvider_configuredDistributor_isAvailableWithoutDiscovery() {
        settings.distributor = "org.example.distributor"
        unifiedPushOps.discovered = ""

        assertEquals(PushProviderAvailability.Available, unifiedPushProvider.availability())
        assertEquals(0, unifiedPushOps.discoverCalls)
    }

    @Test
    fun unifiedPushProvider_discoveredDistributor_isAvailable() {
        settings.distributor = ""
        unifiedPushOps.discovered = "org.example.discovered"

        assertEquals(PushProviderAvailability.Available, unifiedPushProvider.availability())
        assertEquals(1, unifiedPushOps.discoverCalls)
    }

    @Test
    fun unifiedPushProvider_availabilityReflectsLiveSettings() {
        settings.distributor = ""
        unifiedPushOps.discovered = ""
        assertEquals(
            PushProviderAvailability.Unavailable(PushStatusText.NO_DISTRIBUTOR),
            unifiedPushProvider.availability(),
        )

        settings.distributor = "org.example.distributor"
        assertEquals(PushProviderAvailability.Available, unifiedPushProvider.availability())
    }

    // -- UnifiedPushProvider: start/stop mode gating ---------------------

    @Test
    fun unifiedPushProvider_start_inUnifiedPushMode_delegatesToHost() {
        settings.mode = PushMode.UNIFIED_PUSH

        unifiedPushProvider.start()

        assertEquals(1, host.startOrUpdateCalls)
        assertEquals(0, host.stopCalls)
    }

    @Test
    fun unifiedPushProvider_start_inDirectNtfyMode_doesNotDelegate() {
        settings.mode = PushMode.DIRECT_NTFY

        unifiedPushProvider.start()

        assertEquals(0, host.startOrUpdateCalls)
    }

    @Test
    fun unifiedPushProvider_stop_inUnifiedPushMode_delegatesToHost() {
        settings.mode = PushMode.UNIFIED_PUSH

        unifiedPushProvider.stop()

        assertEquals(1, host.stopCalls)
        assertEquals(0, host.startOrUpdateCalls)
    }

    @Test
    fun unifiedPushProvider_stop_inDirectNtfyMode_doesNotDelegate() {
        settings.mode = PushMode.DIRECT_NTFY

        unifiedPushProvider.stop()

        assertEquals(0, host.stopCalls)
    }

    // -- UnifiedPushProvider: test wake and event delivery ---------------

    @Test
    fun unifiedPushProvider_testWake_whenUnavailable_returnsFalseAndDeliversNothing() {
        settings.distributor = ""
        unifiedPushOps.discovered = ""

        assertFalse(unifiedPushProvider.testWake())

        assertEquals(0, host.deliverWakeCalls)
        assertTrue(host.deliveredMessages.isEmpty())
    }

    @Test
    fun unifiedPushProvider_testWake_whenAvailable_deliversExactlyOneWake() {
        settings.distributor = "org.example.distributor"

        assertTrue(unifiedPushProvider.testWake())

        assertEquals(1, host.deliverWakeCalls)
        assertTrue(host.deliveredMessages.isEmpty())
    }

    @Test
    fun unifiedPushProvider_deliverWakeEvent_deliversExactlyOneWake() {
        settings.distributor = "org.example.distributor"

        unifiedPushProvider.deliver(PushProviderEvent.Wake)

        assertEquals(1, host.deliverWakeCalls)
        assertTrue(host.deliveredMessages.isEmpty())
    }

    @Test
    fun unifiedPushProvider_deliverMessageEvent_deliversSameBytesAsMessageAndNoWake() {
        settings.distributor = "org.example.distributor"
        val payload = byteArrayOf(1, 2, 3, 4)

        unifiedPushProvider.deliver(PushProviderEvent.Message(payload))

        assertEquals(0, host.deliverWakeCalls)
        assertEquals(1, host.deliveredMessages.size)
        assertArrayEquals(payload, host.deliveredMessages.single())
    }

    @Test
    fun unifiedPushProvider_state_mirrorsHostState() {
        val hostState = PushRuntimeState(
            active = true,
            connected = true,
            endpointUrl = "https://dist.example/endpoint",
            statusDetail = "Ready",
            lastWakeAtMs = 99L,
        )
        host.state = hostState

        assertEquals(hostState, unifiedPushProvider.state())
    }

    // -- DirectNtfyProvider: identity and availability -------------------

    @Test
    fun directNtfyProvider_hasDirectNtfyIdentity() {
        assertEquals(PushProviderId.DIRECT_NTFY, directNtfyProvider.id)
        assertEquals(PushProviderKind.DIRECT_NTFY, directNtfyProvider.kind)
        assertEquals(PushProviderId.DIRECT_NTFY, PushMode.DIRECT_NTFY.pushProviderId)
    }

    @Test
    fun directNtfyProvider_blankServer_needsConfigurationWithVisibleReason() {
        settings.serverUrl = ""

        assertEquals(
            PushProviderAvailability.NeedsConfiguration(PushStatusText.NTFY_SERVER_NOT_CONFIGURED),
            directNtfyProvider.availability(),
        )

        settings.serverUrl = "   "
        assertEquals(
            PushProviderAvailability.NeedsConfiguration(PushStatusText.NTFY_SERVER_NOT_CONFIGURED),
            directNtfyProvider.availability(),
        )
    }

    @Test
    fun directNtfyProvider_invalidServer_isUnavailableWithVisibleReason() {
        // A URL with "://" and a non-http(s) scheme normalizes to "" in
        // PushConfigHelper.normalizeNtfyServerUrl.
        settings.serverUrl = "ftp://ntfy.example.com"

        assertEquals(
            PushProviderAvailability.Unavailable(PushStatusText.INVALID_NTFY_SERVER),
            directNtfyProvider.availability(),
        )
    }

    @Test
    fun directNtfyProvider_validServer_isAvailable() {
        settings.serverUrl = "https://ntfy.example.com"

        assertEquals(PushProviderAvailability.Available, directNtfyProvider.availability())
    }

    @Test
    fun directNtfyProvider_availabilityReflectsLiveSettings() {
        settings.serverUrl = ""
        assertEquals(
            PushProviderAvailability.NeedsConfiguration(PushStatusText.NTFY_SERVER_NOT_CONFIGURED),
            directNtfyProvider.availability(),
        )

        settings.serverUrl = "https://ntfy.example.com"
        assertEquals(PushProviderAvailability.Available, directNtfyProvider.availability())
    }

    // -- DirectNtfyProvider: start/stop mode gating ----------------------

    @Test
    fun directNtfyProvider_start_inDirectNtfyMode_delegatesToHost() {
        settings.mode = PushMode.DIRECT_NTFY

        directNtfyProvider.start()

        assertEquals(1, host.startOrUpdateCalls)
        assertEquals(0, host.stopCalls)
    }

    @Test
    fun directNtfyProvider_start_inUnifiedPushMode_doesNotDelegate() {
        settings.mode = PushMode.UNIFIED_PUSH

        directNtfyProvider.start()

        assertEquals(0, host.startOrUpdateCalls)
    }

    @Test
    fun directNtfyProvider_stop_inDirectNtfyMode_delegatesToHost() {
        settings.mode = PushMode.DIRECT_NTFY

        directNtfyProvider.stop()

        assertEquals(1, host.stopCalls)
        assertEquals(0, host.startOrUpdateCalls)
    }

    @Test
    fun directNtfyProvider_stop_inUnifiedPushMode_doesNotDelegate() {
        settings.mode = PushMode.UNIFIED_PUSH

        directNtfyProvider.stop()

        assertEquals(0, host.stopCalls)
    }

    // -- DirectNtfyProvider: test wake and event delivery ----------------

    @Test
    fun directNtfyProvider_testWake_whenAvailable_deliversExactlyOneWake() {
        settings.serverUrl = "https://ntfy.example.com"

        assertTrue(directNtfyProvider.testWake())

        assertEquals(1, host.deliverWakeCalls)
        assertTrue(host.deliveredMessages.isEmpty())
    }

    @Test
    fun directNtfyProvider_testWake_whenServerBlank_returnsFalseAndDeliversNothing() {
        settings.serverUrl = ""

        assertFalse(directNtfyProvider.testWake())

        assertEquals(0, host.deliverWakeCalls)
        assertTrue(host.deliveredMessages.isEmpty())
    }

    @Test
    fun directNtfyProvider_testWake_whenServerInvalid_returnsFalseAndDeliversNothing() {
        settings.serverUrl = "ftp://ntfy.example.com"

        assertFalse(directNtfyProvider.testWake())

        assertEquals(0, host.deliverWakeCalls)
        assertTrue(host.deliveredMessages.isEmpty())
    }

    @Test
    fun directNtfyProvider_deliverWakeEvent_deliversExactlyOneWake() {
        settings.serverUrl = "https://ntfy.example.com"

        directNtfyProvider.deliver(PushProviderEvent.Wake)

        assertEquals(1, host.deliverWakeCalls)
        assertTrue(host.deliveredMessages.isEmpty())
    }

    @Test
    fun directNtfyProvider_deliverMessageEvent_deliversExactlyOneWakeAndNoMessage() {
        settings.serverUrl = "https://ntfy.example.com"

        directNtfyProvider.deliver(PushProviderEvent.Message(byteArrayOf(9, 9, 9)))

        // ntfy messages carry no wake semantics beyond "something arrived":
        // the historical bare wake path, never the message path.
        assertEquals(1, host.deliverWakeCalls)
        assertTrue(host.deliveredMessages.isEmpty())
    }

    @Test
    fun directNtfyProvider_state_mirrorsHostState() {
        val hostState = PushRuntimeState(
            active = true,
            connected = false,
            endpointUrl = "https://ntfy.example.com/topic",
            statusDetail = "Connecting",
            lastWakeAtMs = 123L,
        )
        host.state = hostState

        assertEquals(hostState, directNtfyProvider.state())
    }
}
