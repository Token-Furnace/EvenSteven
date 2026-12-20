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

    private class FakeCallbacks : PushWakeCallbacks {
        val logs = mutableListOf<String>()
        val endpointChanges = mutableListOf<String>()
        var wakes = 0
        var serviceStarts = 0
        var startOk = true

        override fun onWakeSip() {
            wakes++
        }

        override fun onEndpointChanged(endpoint: String) {
            endpointChanges += endpoint
        }

        override fun startSipService(): Boolean {
            serviceStarts++
            return startOk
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

    private inner class QueuedScheduler : PushScheduler {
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
                val (delayMs, block) = delayed.removeFirst()
                // Time passes before the task fires, as on the real main looper.
                elapsed.set(elapsed.nowMs() + delayMs)
                block()
            }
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

        fun set(t: Long) {
            now = t
        }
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
    private lateinit var elapsed: FixedClock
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
        elapsed = FixedClock()
        decryptCalls = 0
        PushBindState.clear()
        return PushSession(
            settings = settings,
            wakeCallbacks = callbacks,
            unifiedPush = unifiedPush,
            clientFactory = factory,
            scheduler = scheduler,
            wakeLock = wakeLock,
            clock = clock,
            webPushKeys = FakeKeys(),
            elapsed = elapsed,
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

    // -- ported wake-retry semantics (main a7137445 / #42) --------------

    @Test
    fun successfulWake_recordsHonestStateWithoutRetry() {
        val session = newSession()
        PushBindState.clear()

        session.handleIncomingPushWake()
        scheduler.runAll()

        assertEquals(1, callbacks.serviceStarts)
        assertEquals(1, callbacks.wakes)
        assertTrue(scheduler.delayed.isEmpty())
        assertTrue(session.state.lastWakeOk)
        assertEquals("", session.state.lastWakeError)
        assertEquals(1_000L, session.state.lastWakeAtMs)
        assertFalse(callbacks.logs.any { it.contains("denied") })
    }

    @Test
    fun deniedWake_recordsHonestFailureStateAndRetries() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false

        session.handleIncomingPushWake()
        scheduler.runAll()

        assertEquals(1, callbacks.serviceStarts)
        assertEquals(1, callbacks.wakes)
        assertFalse(session.state.lastWakeOk)
        assertEquals(PushWakeRetry.ERROR_FGS_START_DENIED, session.state.lastWakeError)
        assertEquals(1_000L, session.state.lastWakeAtMs)
        assertTrue(callbacks.logs.any { it.contains("Push wake received — waking SIP") })
        assertTrue(callbacks.logs.any { it.contains("never bound") })
        // First retry scheduled at the 250ms delay of attempt 0.
        assertEquals(1, scheduler.delayed.size)
        assertEquals(250L, scheduler.delayed.first().first)
    }

    @Test
    fun deniedWake_retryChainRunsEveryAttemptInsideWindow() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false

        session.handleIncomingPushWake()
        scheduler.runAll()
        scheduler.fireDelayed()

        // Early start plus retries at attempts 0..3 restart SIP: every attempt
        // may begin inside the 5s window, and the last 2s attempt fires at
        // sinceWake 3750ms where 3750 + 2000 > the window but the start itself
        // is still legal, so the fire-time guard lets it begin. Attempt 4 is
        // out of range, which ends the chain.
        assertEquals(5, callbacks.serviceStarts)
        assertTrue(callbacks.logs.any { it.contains("denied on retry 3") })
        assertTrue(callbacks.logs.any { it.contains("retry exhausted (attempt 4)") })
        assertFalse(callbacks.logs.any { it.contains("window spent") })
        assertFalse(session.state.lastWakeOk)
        assertEquals(PushWakeRetry.ERROR_FGS_START_DENIED, session.state.lastWakeError)
        // Retries never wake SIP again: exactly the one onWakeSip from the wake itself.
        assertEquals(1, callbacks.wakes)
    }

    @Test
    fun retryChain_stopsOnSuccess() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false

        session.handleIncomingPushWake()
        scheduler.runAll()
        callbacks.startOk = true
        scheduler.fireDelayed()

        assertTrue(callbacks.logs.any { it.contains("succeeded on retry 0") })
        assertTrue(session.state.lastWakeOk)
        assertEquals("", session.state.lastWakeError)
        // No further retries after success: early start plus the one retry only.
        assertEquals(2, callbacks.serviceStarts)
    }

    @Test
    fun newerWake_invalidatesPendingRetryChain() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false

        session.handleIncomingPushWake()
        scheduler.runAll()
        val pending = scheduler.delayed.size
        assertTrue(pending > 0)

        // A second wake bumps the generation: the first chain must not restart SIP.
        callbacks.startOk = true
        session.handleIncomingPushWake()
        scheduler.runAll()
        scheduler.fireDelayed()

        assertTrue(callbacks.logs.none { it.contains("denied on retry") })
        assertTrue(callbacks.logs.none { it.contains("succeeded on retry") })
        // Two early starts only: the stale chain restarts nothing.
        assertEquals(2, callbacks.serviceStarts)
        assertEquals(2, callbacks.wakes)
    }

    @Test
    fun stop_invalidatesPendingRetryChain() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false

        session.handleIncomingPushWake()
        scheduler.runAll()
        assertTrue(scheduler.delayed.isNotEmpty())

        session.stop()
        scheduler.fireDelayed()

        assertTrue(callbacks.logs.none { it.contains("denied on retry") })
        assertTrue(callbacks.logs.none { it.contains("succeeded on retry") })
        // The cancelled chain restarts nothing: early start only.
        assertEquals(1, callbacks.serviceStarts)
    }

    @Test
    fun staleBind_lendsNoRaiseWindow_retriesAnchorAtWakeReceipt() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false
        elapsed.set(1_000L)
        PushBindState.onBound(1_000L)
        elapsed.set(7_000L) // bind is 6s old: older than the 5s raise window

        session.handleIncomingPushWake()
        scheduler.runAll()

        assertEquals(1, callbacks.serviceStarts)
        // The stale bind is ignored exactly like no bind: the wake receipt
        // anchors the budget, so attempt 0 still fits inside the window and
        // retries continue instead of being suppressed by the old bind.
        assertEquals(1, scheduler.delayed.size)
        assertEquals(250L, scheduler.delayed.first().first)
        assertTrue(callbacks.logs.any { it.contains("bind age 6000 ms") })
        scheduler.fireDelayed()
        assertTrue(callbacks.logs.any { it.contains("denied on retry 0") })
        PushBindState.clear()
    }

    @Test
    fun freshBind_anchorsBudgetAtLaterOfWakeAndBind() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false
        clock.set(1_000L)
        PushBindState.onBound(1_000L)
        clock.set(2_000L) // bind 1s old; wake just received
        elapsed.set(2_000L) // monotonic domain agrees: bind age 1000ms

        session.handleIncomingPushWake()
        scheduler.runAll()

        // Budget anchor = max(sinceWake ~0, bindAge 1000) = 1000ms: attempt 0 (250) fits.
        assertEquals(1, scheduler.delayed.size)
        assertEquals(250L, scheduler.delayed.first().first)
        scheduler.fireDelayed()
        assertTrue(callbacks.logs.any { it.contains("denied on retry 0") })
        PushBindState.clear()
    }

    @Test
    fun windowSpentAtFireTime_stopsRetry() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false
        elapsed.set(1_000L)

        session.handleIncomingPushWake()
        scheduler.runAll()
        // 4.9s pass before the retry fires: only 100ms of window left, delay 250 would exceed it.
        elapsed.set(5_900L)
        scheduler.fireDelayed()

        assertTrue(callbacks.logs.any { it.contains("retry window spent (attempt 0)") })
        assertEquals(1, callbacks.serviceStarts) // early start only: the retry never restarts SIP
    }

    @Test
    fun messageWakeWord_wakesWithoutDecryption() {
        val session = newSession()
        PushBindState.clear()
        settings.webPushEncrypted = true

        session.handleUnifiedPushMessage("evensteven-messages".toByteArray())
        scheduler.runAll()

        assertEquals(0, decryptCalls)
        assertEquals(1, wakeLock.acquisitions)
        assertEquals(1, callbacks.serviceStarts)
        assertEquals(1, callbacks.wakes)
    }

    @Test
    fun messageWakeWordConstant_matchesMain() {
        assertEquals("evensteven-messages", PushSession.MESSAGE_WAKE.decodeToString())
    }

    @Test
    fun boundaryElapsedPlusDelayEqualsWindow_stillRetries() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false
        elapsed.set(1_000L)

        session.handleIncomingPushWake()
        scheduler.runAll()
        // At fire time (after the fake advances the 250ms delay) sinceWake is 4750ms:
        // 4750 + 250 == 5000 exactly, the boundary the window still allows.
        elapsed.set(5_500L)
        scheduler.fireDelayed()

        assertTrue(callbacks.logs.any { it.contains("denied on retry 0") })
        assertEquals(2, callbacks.serviceStarts)
        assertFalse(callbacks.logs.any { it.contains("window spent") })
    }

    @Test
    fun clockBackwards_exhaustsRetryImmediately() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false

        session.handleIncomingPushWake()
        elapsed.set(900L) // monotonic clock jumped backwards before the round-trip lands
        scheduler.runAll()

        assertTrue(scheduler.delayed.isEmpty())
        assertTrue(callbacks.logs.any { it.contains("retry exhausted (attempt 0)") })
        assertEquals(1, callbacks.serviceStarts)
    }

    @Test
    fun messageWakeWordUnencrypted_stillWakesWithoutDecrypt() {
        val session = newSession()
        PushBindState.clear()
        settings.webPushEncrypted = false

        session.handleUnifiedPushMessage("evensteven-messages".toByteArray())
        scheduler.runAll()

        assertEquals(0, decryptCalls)
        assertEquals(1, callbacks.wakes)
    }

    // -- #667 wake-honesty port: terminal failure, window boundary, atomic generation --

    @Test
    fun terminalFailure_correctsRecordedSuccessAndKeepsWakeTime() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = true

        session.handleIncomingPushWake()
        scheduler.runAll()
        assertTrue(session.state.lastWakeOk)
        assertEquals("", session.state.lastWakeError)
        val wakeAt = session.state.lastWakeAtMs

        session.onSipForegroundStartFailed()

        assertFalse(session.state.lastWakeOk)
        assertEquals(PushWakeRetry.ERROR_FGS_START_FAILED, session.state.lastWakeError)
        assertEquals(wakeAt, session.state.lastWakeAtMs)
        assertTrue(callbacks.logs.any { it.contains("Push wake: SIP foreground service failed to start") })
    }

    @Test
    fun terminalFailure_invalidatesPendingRetryChain() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false

        session.handleIncomingPushWake()
        scheduler.runAll()
        assertTrue(scheduler.delayed.isNotEmpty())

        // The terminal failure supersedes the in-flight chain before it fires.
        session.onSipForegroundStartFailed()
        scheduler.fireDelayed()

        assertTrue(callbacks.logs.none { it.contains("denied on retry") })
        assertTrue(callbacks.logs.none { it.contains("succeeded on retry") })
        assertEquals(PushWakeRetry.ERROR_FGS_START_FAILED, session.state.lastWakeError)
        // Early start only: the superseded chain restarts nothing.
        assertEquals(1, callbacks.serviceStarts)
    }

    @Test
    fun stopBetweenWakeDispatchAndRoundTrip_invalidatesChain() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false

        session.handleIncomingPushWake()
        // stop() bumps the generation before the scheduler round-trip lands.
        session.stop()
        scheduler.runAll()

        assertTrue(scheduler.delayed.isEmpty())
        assertEquals(1, callbacks.serviceStarts)
        assertTrue(callbacks.logs.none { it.contains("denied on retry") })
    }

    @Test
    fun fireTimeBoundary_exactlyWindowStillStartsRetry() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false
        elapsed.set(1_000L)

        session.handleIncomingPushWake()
        scheduler.runAll()
        // Fire-time sinceWake lands exactly on the 5000ms window edge.
        elapsed.set(5_750L)
        scheduler.fireDelayed()

        assertTrue(callbacks.logs.any { it.contains("denied on retry 0") })
        assertEquals(2, callbacks.serviceStarts)
        assertFalse(callbacks.logs.any { it.contains("window spent") })
    }

    @Test
    fun fireTimeBoundary_oneMsPastWindowSpendsRetry() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false
        elapsed.set(1_000L)

        session.handleIncomingPushWake()
        scheduler.runAll()
        elapsed.set(5_751L)
        scheduler.fireDelayed()

        assertTrue(callbacks.logs.any { it.contains("retry window spent (attempt 0)") })
        assertEquals(1, callbacks.serviceStarts)
        assertFalse(callbacks.logs.any { it.contains("denied on retry 0") })
    }

    @Test
    fun concurrentWakeWhileStopping_generationStaysAtomic() {
        val session = newSession()
        PushBindState.clear()
        callbacks.startOk = false
        val failures = mutableListOf<Throwable>()

        val worker = Thread {
            repeat(25) {
                runCatching { session.handleIncomingPushWake() }.onFailure { failures += it }
            }
        }
        worker.start()
        repeat(25) { runCatching { session.stop() }.onFailure { failures += it } }
        worker.join()
        scheduler.runAll()
        scheduler.fireDelayed()

        assertTrue(failures.isEmpty())
        // The atomic generation kept every chain consistent: whatever the
        // interleaving, no superseded chain restarted SIP after the stop.
        assertTrue(callbacks.logs.none { it.contains("succeeded on retry") })
        PushBindState.clear()
    }
}
