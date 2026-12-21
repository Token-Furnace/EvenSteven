package org.evensteven.phone.push

/**
 * Shared pure-JVM fakes for the push test suites (#19 slice 7 part C).
 *
 * Extracted verbatim from PushSessionTest so the provider-contract suite and
 * the session suite exercise the same harness instead of forking it.
 */

class FakeSettings : PushSettingsProvider {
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
    override fun setNtfyAuthToken(token: String) {}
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

class FakeCallbacks : PushWakeCallbacks {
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

    var startOk = true

    override fun startSipService(): Boolean {
        serviceStarts++
        return startOk
    }

    override fun log(category: String) {
        logs += category
    }
}

class FakeClient(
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

class FakeClientFactory : PushClientFactory {
    val created = mutableListOf<FakeClient>()

    /** The wake callback of the latest client, so a test can deliver a provider wake. */
    var lastOnWake: (() -> Unit)? = null

    /** The log sink of the latest client. */
    var lastLogSink: ((String) -> Unit)? = null

    override fun create(
        sseUrl: String,
        authToken: String,
        onStateChanged: (Boolean, String) -> Unit,
        onWake: () -> Unit,
        logSink: (String) -> Unit,
    ): PushClient {
        lastOnWake = onWake
        lastLogSink = logSink
        return FakeClient(sseUrl, authToken, onStateChanged).also { created += it }
    }
}

class FakeUnifiedPush : PushUnifiedPushOps {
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

class QueuedScheduler : PushScheduler {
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

    fun fireDelayed() {
        while (delayed.isNotEmpty()) {
            val (_, block) = delayed.removeFirst()
            block()
        }
    }
}

class RecordingWakeLock : PushWakeLock {
    var acquisitions = 0

    override fun acquireBriefWakeLock() {
        acquisitions++
    }
}

class FixedClock(private var now: Long = 1_000L) : PushClock, PushMonotonicClock {
    override fun nowMs(): Long = now

    fun set(t: Long) {
        now = t
    }
}

class FakeKeys : WebPushKeyProvider {
    override fun getOrCreateKeys(): WebPushCrypto.Keys =
        WebPushCrypto.Keys(ByteArray(0), ByteArray(0), ByteArray(0))
}

/**
 * Recording [PushProviderHost] so providers can be tested without a session:
 * every host entry is counted and message payloads are kept verbatim.
 */
class RecordingProviderHost : PushProviderHost {

    override var state: PushRuntimeState = PushRuntimeState()

    var starts = 0
    var stops = 0
    var wakes = 0
    val messages = mutableListOf<ByteArray>()

    override fun startOrUpdate() {
        starts++
    }

    override fun stop() {
        stops++
    }

    override fun deliverWake() {
        wakes++
    }

    override fun deliverMessage(payload: ByteArray) {
        messages += payload
    }
}

