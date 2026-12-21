package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The session-proof for [PushProviderHost]: [PushSession] is the only
 * production host, so the provider adapters' wake/message calls must land
 * on exactly the historical wake path (see `PushSessionTest` for the full
 * session semantics; this file only proves the host delegation).
 *
 * Prerequisite: slice 7 makes `PushSession` implement [PushProviderHost] -
 * `state` as the session state, `deliverWake()` delegating to
 * `handleIncomingPushWake()`, and `deliverMessage(payload)` delegating to
 * `handleUnifiedPushMessage(payload)` (`startOrUpdate()`/`stop()` already
 * match the host names). The branch `PushSession` does not declare the
 * interface yet, so this file is written against the attached
 * `PushProviderHost` contract, not against the branch class as-is. The
 * fakes below are copied from the `PushSessionTest` fake style.
 */
class PushSessionProviderHostTest {

    private class FakeSettings : PushSettingsProvider {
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

        override fun startSipService(): Boolean {
            serviceStarts++
            return true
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

        override fun start() {
            starts++
        }

        override fun stop() {
            stops++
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
        val delayed = mutableListOf<Pair<Long, () -> Unit>>()

        override fun post(block: () -> Unit) {
            tasks.addLast(block)
        }

        override fun postDelayed(block: () -> Unit, delayMs: Long) {
            delayed += delayMs to block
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

    private class FixedClock(private var now: Long = 1_000L) : PushClock, PushMonotonicClock {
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
            elapsed = clock,
            decrypt = { _, _ ->
                decryptCalls++
                decryptResult
            },
        )
    }

    @Test
    fun deliverWake_isExactlyHandleIncomingPushWake() {
        val session = newSession()
        val host: PushProviderHost = session

        host.deliverWake()
        scheduler.runAll()

        // The brief wake lock is taken synchronously, then the scheduled
        // block publishes lastWakeAtMs, logs, starts SIP and wakes it:
        // one of each, nothing extra. This is the same observable outcome
        // PushSessionTest asserts for handleIncomingPushWake().
        assertEquals(1, wakeLock.acquisitions)
        assertEquals(1, callbacks.wakes)
        assertEquals(1, callbacks.serviceStarts)
        assertEquals(1_000L, session.state.lastWakeAtMs)
        assertEquals(1, callbacks.logs.size)
        assertTrue(callbacks.logs.any { it.contains("Push wake received") })

        // The host state is the session state the providers publish.
        assertEquals(session.state, host.state)
    }

    @Test
    fun deliverMessage_cancelPayloadSuppressesWakeWhilePlainPayloadWakes() {
        val session = newSession()
        val host: PushProviderHost = session

        // Plain payload (encrypted Web Push off): the message itself wakes.
        host.deliverMessage(byteArrayOf(1, 2, 3))
        scheduler.runAll()

        assertEquals(0, decryptCalls)
        assertEquals(1, wakeLock.acquisitions)
        assertEquals(1, callbacks.serviceStarts)
        assertEquals(1, callbacks.wakes)

        // Cancel payload: with encrypted Web Push on, the decrypted JSON
        // is {"type":"cancel"}, so the historical path suppresses the wake
        // (no new lock, service start or SIP wake) and only logs it.
        settings.webPushEncrypted = true
        val cancelJson = "{\"type\":\"cancel\"}"
        decryptResult = cancelJson.toByteArray()
        host.deliverMessage(cancelJson.toByteArray())
        scheduler.runAll()

        assertEquals(1, decryptCalls)
        assertEquals(1, wakeLock.acquisitions)
        assertEquals(1, callbacks.serviceStarts)
        assertEquals(1, callbacks.wakes)
        assertTrue(callbacks.logs.any { it.contains("cancelled") })
    }
}
