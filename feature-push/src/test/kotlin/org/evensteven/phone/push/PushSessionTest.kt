package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Semantics of the pure push session, exercised with fakes: no Android, no
 * real SSE client, no real distributor.
 */
class PushSessionTest {

    private class FakeSettings : PushSettingsProvider {
        // Plain mutable test knobs; the contract properties read them so the
        // property setters do not clash with the interface's set* methods.
        var enabled = true
        var mode = PushMode.DIRECT_NTFY
        var distributor = ""
        var endpoint = ""
        var serverUrl = "https://ntfy.example.com"
        var topic = "topic"
        var rfc8599 = false
        var webPushEncrypted = false
        var token = "device-token"
        var authToken = ""
        val setDistributors = mutableListOf<String>()
        val setEndpoints = mutableListOf<String>()
        val setTopics = mutableListOf<String>()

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
        override fun setPushDistributorPackage(packageName: String) {
            distributor = packageName
            setDistributors += packageName
        }

        override fun setPushUnifiedEndpoint(endpoint: String) {
            this.endpoint = endpoint
            setEndpoints += endpoint
        }

        override fun setPushNtfyTopic(topic: String) {
            this.topic = topic
            setTopics += topic
        }
    }

    private class FakeCallbacks : PushWakeCallbacks {
        val logs = mutableListOf<String>()
        val endpointChanges = mutableListOf<String>()
        var wakes = 0
        var serviceStarts = 0

        override fun onWakeSip() {
            wakes++
        }

        override fun onEndpointChanged(endpoint: String) {
            endpointChanges += endpoint
        }

        override fun startSipService() {
            serviceStarts++
        }

        override fun log(category: String) {
            logs += category
        }
    }

    private class FakeClient(
        val sseUrl: String,
        val authToken: String,
        val onStateChanged: (Boolean, String) -> Unit,
    ) : PushClient {
        var starts = 0
        var stops = 0
        var reconnects = 0
        var notifyOnStop = false

        override fun start() {
            starts++
        }

        override fun stop() {
            stops++
            if (notifyOnStop) onStateChanged(false, "Stopped")
        }

        override fun reconnectNow() {
            reconnects++
        }
    }

    private class FakeClientFactory : PushClientFactory {
        val created = mutableListOf<FakeClient>()

        override fun create(
            sseUrl: String,
            authToken: String,
            onStateChanged: (Boolean, String) -> Unit,
            onWake: () -> Unit,
            logSink: (String) -> Unit,
        ): PushClient = FakeClient(sseUrl, authToken, onStateChanged).also { created += it }
    }

    private class FakeUnifiedPush : PushUnifiedPushOps {
        var discovered = ""
        val registers = mutableListOf<Pair<String, String>>()
        val unregisters = mutableListOf<Pair<String, String>>()

        override fun discoverDistributorPackage(): String = discovered

        override fun register(distributorPackage: String, token: String) {
            registers += distributorPackage to token
        }

        override fun unregister(distributorPackage: String, token: String) {
            unregisters += distributorPackage to token
        }
    }

    private class QueuedScheduler : PushScheduler {
        private val tasks = ArrayDeque<() -> Unit>()

        override fun post(block: () -> Unit) {
            tasks.addLast(block)
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst()()
        }
    }

    private class RecordingWakeLock : PushWakeLock {
        var acquisitions = 0

        override fun acquireBriefWakeLock() {
            acquisitions++
        }
    }

    private class FixedClock(private var now: Long = 1_000L) : PushClock {
        override fun nowMs(): Long = now
    }

    private class FakeKeys : WebPushKeyProvider {
        override fun getOrCreateKeys(): WebPushCrypto.Keys =
            WebPushCrypto.Keys(ByteArray(0), ByteArray(0), ByteArray(0))
    }

    private lateinit var settings: FakeSettings
    private lateinit var callbacks: FakeCallbacks
    private lateinit var unifiedPush: FakeUnifiedPush
    private lateinit var factory: FakeClientFactory
    private lateinit var scheduler: QueuedScheduler
    private lateinit var wakeLock: RecordingWakeLock
    private lateinit var clock: FixedClock
    private var decryptResult: ByteArray? = null
    private var decryptCalls = 0

    private fun newSession(): PushSession {
        settings = FakeSettings()
        callbacks = FakeCallbacks()
        unifiedPush = FakeUnifiedPush()
        factory = FakeClientFactory()
        scheduler = QueuedScheduler()
        wakeLock = RecordingWakeLock()
        clock = FixedClock()
        decryptCalls = 0
        return PushSession(
            settings = settings,
            wakeCallbacks = callbacks,
            unifiedPush = unifiedPush,
            clientFactory = factory,
            scheduler = scheduler,
            wakeLock = wakeLock,
            clock = clock,
            webPushKeys = FakeKeys(),
            decrypt = { _, _ ->
                decryptCalls++
                decryptResult
            },
        )
    }

    // -- direct-ntfy transport lifetime ---------------------------------

    @Test
    fun disabled_stopsClientAndPublishesInactiveState() {
        val session = newSession()
        session.startOrUpdate()
        val client = factory.created.single()

        settings.enabled = false
        session.startOrUpdate()
        scheduler.runAll()

        assertEquals(1, client.stops)
        assertFalse(session.state.active)
        assertFalse(session.state.connected)
        assertEquals("", session.state.endpointUrl)
        assertEquals("", session.state.statusDetail)
    }

    @Test
    fun identicalSseSignature_keepsExistingClient() {
        val session = newSession()
        session.startOrUpdate()
        session.startOrUpdate()

        assertEquals(1, factory.created.size)
        assertEquals(1, factory.created.single().starts)
        assertEquals(0, factory.created.single().stops)
    }

    @Test
    fun changedServerTopicOrToken_stopsThenStarts() {
        val session = newSession()
        session.startOrUpdate()
        val first = factory.created.single()

        settings.topic = "other"
        session.startOrUpdate()
        assertEquals(1, first.stops)
        assertEquals(2, factory.created.size)
        assertEquals("https://ntfy.example.com/other/sse", factory.created[1].sseUrl)

        val second = factory.created[1]
        settings.authToken = "secret"
        session.startOrUpdate()
        assertEquals(1, second.stops)
        assertEquals(3, factory.created.size)
        assertEquals("secret", factory.created[2].authToken)

        val third = factory.created[2]
        settings.serverUrl = "https://ntfy2.example.com"
        session.startOrUpdate()
        assertEquals(1, third.stops)
        assertEquals(4, factory.created.size)
        assertEquals("https://ntfy2.example.com/other/sse", factory.created[3].sseUrl)
    }

    @Test
    fun modeSwitch_stopsDirectTransportAndRestartsItOnSwitchBack() {
        val session = newSession()
        session.startOrUpdate()
        val direct = factory.created.single()

        settings.mode = PushMode.UNIFIED_PUSH
        settings.distributor = "org.example.dist"
        session.startOrUpdate()
        assertEquals(1, direct.stops)
        assertEquals(listOf("org.example.dist" to "device-token"), unifiedPush.registers)

        // UnifiedPush mode registers again on every start; there is no SSE
        // signature to deduplicate it.
        session.startOrUpdate()
        assertEquals(2, unifiedPush.registers.size)

        settings.mode = PushMode.DIRECT_NTFY
        session.startOrUpdate()
        assertEquals(2, factory.created.size)
        assertEquals(1, factory.created[1].starts)
    }

    @Test
    fun networkAvailable_reconnectsOnlyDirectModeWhileDisconnected() {
        val session = newSession()
        session.startOrUpdate()
        val client = factory.created.single()

        session.onNetworkAvailable()
        assertEquals(1, client.reconnects)

        client.onStateChanged(true, "Connected")
        scheduler.runAll()
        assertTrue(session.state.connected)
        session.onNetworkAvailable()
        assertEquals(1, client.reconnects)

        settings.mode = PushMode.UNIFIED_PUSH
        settings.distributor = "org.example.dist"
        session.onNetworkAvailable()
        assertEquals(1, client.reconnects)
    }

    @Test
    fun networkAvailable_withoutClient_startsSession() {
        val session = newSession()
        session.onNetworkAvailable()
        assertEquals(1, factory.created.size)
    }

    @Test
    fun stop_clearsClientAndDeactivatesState() {
        val session = newSession()
        session.startOrUpdate()
        val client = factory.created.single()
        client.onStateChanged(true, "Connected")
        scheduler.runAll()

        session.stop()
        assertFalse(session.state.active)
        assertFalse(session.state.connected)

        // The SSE signature is cleared too: an identical config starts a new
        // client instead of reusing the torn-down one.
        session.startOrUpdate()
        assertEquals(2, factory.created.size)
    }

    @Test
    fun staleClientStateAfterDisable_isIgnored() {
        val session = newSession()
        session.startOrUpdate()
        val client = factory.created.single()
        client.notifyOnStop = true

        settings.enabled = false
        session.startOrUpdate()
        scheduler.runAll()

        assertFalse(session.state.active)
        assertFalse(session.state.connected)
    }

    // -- UnifiedPush registration results ------------------------------

    @Test
    fun endpointTokenMismatch_isIgnored() {
        val session = newSession()
        settings.token = "expected"

        session.onUnifiedPushNewEndpoint("other", "https://dist/endpoint")
        session.onUnifiedPushRegistrationFailed("other")
        session.onUnifiedPushUnregistered("other")
        scheduler.runAll()

        assertTrue(settings.setEndpoints.isEmpty())
        assertTrue(callbacks.endpointChanges.isEmpty())
        assertTrue(callbacks.logs.isEmpty())
    }

    @Test
    fun matchingEndpoint_isPersistedAndAnnounced() {
        val session = newSession()

        session.onUnifiedPushNewEndpoint("device-token", "https://dist/endpoint")
        assertEquals(listOf("https://dist/endpoint"), settings.setEndpoints)
        scheduler.runAll()

        assertTrue(session.state.connected)
        assertEquals("https://dist/endpoint", session.state.endpointUrl)
        assertEquals(listOf("https://dist/endpoint"), callbacks.endpointChanges)
    }

    @Test
    fun unregistered_clearsEndpointAndAnnouncesChange() {
        val session = newSession()
        settings.endpoint = "https://dist/old"

        session.onUnifiedPushUnregistered("device-token")
        scheduler.runAll()

        assertEquals("", settings.endpoint)
        assertFalse(session.state.connected)
        assertEquals("", session.state.endpointUrl)
        assertEquals(listOf(""), callbacks.endpointChanges)
    }

    // -- message wake path ---------------------------------------------

    @Test
    fun plainMessage_wakesSip() {
        val session = newSession()

        session.handleUnifiedPushMessage(byteArrayOf(1, 2, 3))
        assertEquals(0, decryptCalls)
        scheduler.runAll()

        assertEquals(1, wakeLock.acquisitions)
        assertEquals(1, callbacks.serviceStarts)
        assertEquals(1, callbacks.wakes)
        assertEquals(1_000L, session.state.lastWakeAtMs)
    }

    @Test
    fun decryptedNonCancelPayload_wakesSip() {
        val session = newSession()
        settings.webPushEncrypted = true
        decryptResult = "{\"type\":\"call\"}".toByteArray()

        session.handleUnifiedPushMessage(byteArrayOf(1))
        scheduler.runAll()

        assertEquals(1, decryptCalls)
        assertEquals(1, callbacks.wakes)
    }

    @Test
    fun webPushDecryptFailure_dropsWake() {
        val session = newSession()
        settings.webPushEncrypted = true
        decryptResult = null

        session.handleUnifiedPushMessage(byteArrayOf(1, 2, 3))
        scheduler.runAll()

        assertEquals(1, decryptCalls)
        assertEquals(0, wakeLock.acquisitions)
        assertEquals(0, callbacks.serviceStarts)
        assertEquals(0, callbacks.wakes)
        assertTrue(callbacks.logs.any { it.contains("not encrypted") })
    }

    @Test
    fun cancelPayload_suppressesWake() {
        val session = newSession()
        settings.webPushEncrypted = true
        decryptResult = "{\"type\":\"cancel\"}".toByteArray()

        session.handleUnifiedPushMessage(byteArrayOf(1))
        scheduler.runAll()

        assertEquals(1, decryptCalls)
        assertEquals(0, wakeLock.acquisitions)
        assertEquals(0, callbacks.serviceStarts)
        assertEquals(0, callbacks.wakes)
        assertTrue(callbacks.logs.any { it.contains("cancelled") })
    }

    // -- provider host delegation (#19 slice 7) -------------------------

    @Test
    fun providerHost_deliverWake_isTheNormalWakePath() {
        val session = newSession()
        val host: PushProviderHost = session

        host.deliverWake()
        scheduler.runAll()

        // Same observable wake as handleIncomingPushWake(): one lock, one
        // service start, one SIP wake, one published lastWakeAt.
        assertEquals(1, wakeLock.acquisitions)
        assertEquals(1, callbacks.serviceStarts)
        assertEquals(1, callbacks.wakes)
        assertEquals(1_000L, session.state.lastWakeAtMs)
        assertEquals(session.state, host.state)
    }

    @Test
    fun providerHost_deliverMessage_keepsTheCancelRule() {
        val session = newSession()
        val host: PushProviderHost = session

        host.deliverMessage(byteArrayOf(1, 2, 3))
        scheduler.runAll()
        assertEquals(1, callbacks.wakes)

        settings.webPushEncrypted = true
        decryptResult = "{\"type\":\"cancel\"}".toByteArray()
        host.deliverMessage(byteArrayOf(1))
        scheduler.runAll()
        assertEquals(1, callbacks.wakes)
        assertTrue(callbacks.logs.any { it.contains("cancelled") })
    }
}
