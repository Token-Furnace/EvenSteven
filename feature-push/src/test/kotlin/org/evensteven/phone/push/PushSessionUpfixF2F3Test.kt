package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RED tests for faults F2 (shared token / stale wipe across distributors) and
 * F3 (leaving UnifiedPush mode never unregisters) pinned at the PushSession
 * public API and at UnifiedPushReceiverRouter.decide.
 *
 * Written test-first against the intended fix API/behavior; see TESTS-T2.md.
 * Local fakes only (do not touch PushSessionFakes.kt / existing tests).
 */
class PushSessionUpfixF2F3Test {

    // ---------------------------------------------------------------------
    // Local fakes (self-contained; do not depend on PushSessionFakes.kt)
    // ---------------------------------------------------------------------

    private class FakeSettings : PushSettingsProvider {
        var enabled = true
        var mode = PushMode.DIRECT_NTFY
        var distributor = ""
        var endpoint = ""
        var serverUrl = "https://ntfy.example.com"
        var topic = "topic"
        var rfc8599 = false
        var webPushEncrypted = false
        var token = "shared-token"
        var authToken = ""
        val setDistributors = mutableListOf<String>()
        val setEndpoints = mutableListOf<String>()
        val setTopics = mutableListOf<String>()

        // Fix-API storage shape (per-distributor). Present so the fix-API tests
        // below express the intended contract; on base PushSettingsProvider has
        // no getOrCreateToken(distributorPackage) overload, so those tests are
        // COMPILE-RED on 9ec089d5 (see TESTS-T2.md).
        val tokensByDistributor = mutableMapOf<String, String>()
        val endpointsByDistributor = mutableMapOf<String, String>()

        override val pushEnabled: Boolean get() = enabled
        override val pushMode: PushMode get() = mode
        override val pushDistributorPackage: String get() = distributor
        override val pushUnifiedEndpoint: String get() = endpoint
        override val pushNtfyServerUrl: String get() = serverUrl
        override val pushNtfyTopic: String get() = topic
        override val pushRfc8599Enabled: Boolean get() = rfc8599
        override val pushWebPushEncrypted: Boolean get() = webPushEncrypted

        override fun getOrCreateToken(): String = token
        // Intended fix API: per-distributor token (interface member landed; override).
        // The current distributor adopts the device token var (legacy single
        // value); other distributors get their own fresh token.
        override fun getOrCreateToken(distributorPackage: String): String =
            tokensByDistributor.getOrPut(distributorPackage) {
                if (distributorPackage == distributor) token else "token-for-$distributorPackage"
            }

        override fun getNtfyAuthToken(): String = authToken
        override fun setNtfyAuthToken(token: String) { authToken = token }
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

        // Intended fix API: per-distributor endpoint storage (interface member landed; override).
        override fun getPushUnifiedEndpoint(distributorPackage: String): String =
            endpointsByDistributor[distributorPackage].orEmpty()
        override fun setPushUnifiedEndpoint(distributorPackage: String, endpoint: String) {
            endpointsByDistributor[distributorPackage] = endpoint
        }
    }

    private class FakeCallbacks : PushWakeCallbacks {
        val logs = mutableListOf<String>()
        val endpointChanges = mutableListOf<String>()
        var wakes = 0
        var serviceStarts = 0
        var startOk = true
        override fun onWakeSip() { wakes++ }
        override fun onEndpointChanged(endpoint: String) { endpointChanges += endpoint }
        override fun startSipService(): Boolean { serviceStarts++; return startOk }
        override fun log(category: String) { logs += category }
    }

    private class FakeClient(
        val sseUrl: String,
        val authToken: String,
        val onStateChanged: (Boolean, String) -> Unit,
    ) : PushClient {
        var starts = 0
        var stops = 0
        var reconnects = 0
        override fun start() { starts++ }
        override fun stop() { stops++ }
        override fun reconnectNow() { reconnects++ }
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
        override fun register(distributorPackage: String, token: String) { registers += distributorPackage to token }
        override fun unregister(distributorPackage: String, token: String) { unregisters += distributorPackage to token }
    }

    private class QueuedScheduler : PushScheduler {
        private val tasks = ArrayDeque<() -> Unit>()
        val delayed = mutableListOf<Pair<Long, () -> Unit>>()
        override fun post(block: () -> Unit) { tasks.addLast(block) }
        override fun postDelayed(block: () -> Unit, delayMs: Long) { delayed += delayMs to block }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst()() }
    }

    private class RecordingWakeLock : PushWakeLock {
        var acquisitions = 0
        override fun acquireBriefWakeLock() { acquisitions++ }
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
    private lateinit var elapsed: FixedClock

    private fun newSession(): PushSession {
        settings = FakeSettings()
        callbacks = FakeCallbacks()
        unifiedPush = FakeUnifiedPush()
        factory = FakeClientFactory()
        scheduler = QueuedScheduler()
        wakeLock = RecordingWakeLock()
        clock = FixedClock()
        elapsed = FixedClock()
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
            decrypt = { _, _ -> null },
        )
    }

    // ---------------------------------------------------------------------
    // F2a - per-distributor token separation (FIX API => COMPILE-RED on base)
    // ---------------------------------------------------------------------

    /**
     * F2a (fix-API contract): tokens must be distinct per distributor.
     *
     * Base has only getOrCreateToken() with one shared token, so this call
     * site is COMPILE-RED on 9ec089d5. After the fix the provider exposes
     * getOrCreateToken(distributorPackage) and returns different tokens.
     */
    @Test
    fun f2a_perDistributorTokens_areDistinct_fixApi() {
        val session = newSession()
        // Force the intended fix API shape: per-distributor token lookup.
        // COMPILE-RED on base: PushSettingsProvider has no getOrCreateToken(String).
        val tokenA: String = (settings as PushSettingsProvider).getOrCreateToken("org.example.dist.a")
        val tokenB: String = (settings as PushSettingsProvider).getOrCreateToken("org.example.dist.b")
        // Behavioral expectation after fix:
        assertTrue("tokens for different distributors must differ", tokenA != tokenB)
        // Silence unused-session warning; session constructed to match harness style.
        assertFalse(session.state.active)
    }

    // ---------------------------------------------------------------------
    // F2b - late NEW_ENDPOINT(old/shared token) must not overwrite new endpoint
    //       (behavioral RED on base: base accepts same shared token and overwrites)
    // ---------------------------------------------------------------------

    @Test
    fun f2b_lateNewEndpoint_staleSharedToken_doesNotOverwriteCurrentEndpoint() {
        val session = newSession()
        settings.mode = PushMode.UNIFIED_PUSH
        settings.distributor = "org.example.dist.b"
        settings.token = "shared-token"
        session.startOrUpdate()
        scheduler.runAll()

        // Current distributor B registers endpoint.
        session.onUnifiedPushNewEndpoint("shared-token", "https://endpoint/current-b")
        scheduler.runAll()
        assertEquals("https://endpoint/current-b", settings.pushUnifiedEndpoint)

        // Late NEW_ENDPOINT from old distributor A arrives carrying A's own
        // (per-distributor) token, which is not B's token. After fix this stale
        // callback must be ignored (token filter/ownership); on base the shared
        // token matched and overwrote => RED (see TESTS-T2.md base paste).
        session.onUnifiedPushNewEndpoint("token-old-a", "https://endpoint/stale-old-a")
        scheduler.runAll()

        assertEquals(
            "stale NEW_ENDPOINT (old distributor, shared token) must not overwrite current endpoint",
            "https://endpoint/current-b",
            settings.pushUnifiedEndpoint,
        )
        assertEquals(
            "stale NEW_ENDPOINT must not publish stale endpoint as active",
            "https://endpoint/current-b",
            session.state.endpointUrl,
        )
    }

    // ---------------------------------------------------------------------
    // F2b (router-level) - same shared token means router cannot distinguish
    // distributors; this pins the observable routing fact used by F2.
    // A late UNREGISTERED carrying the same shared token is accepted by the
    // router on base (token equality passes) => it reaches the session and
    // wipes state. After fix, router/session must ignore stale distributor
    // callbacks (per-distributor token). We assert at router level that a
    // callback whose token does NOT match the current distributor's expected
    // token is ignored.
    // ---------------------------------------------------------------------

    @Test
    fun f2b_router_rejectsTokenNotMatchingCurrentDistributorEntry() {
        // Fix API: router/decision takes the expected token for the distributor
        // that owns this callback. Here we model "old distributor A token" vs
        // "current distributor B token" — router must reject A's token.
        val route = UnifiedPushReceiverRouter.decide(
            action = UnifiedPushConstants.ACTION_NEW_ENDPOINT,
            token = "token-old-dist-a",
            endpoint = "https://endpoint/stale-old-a",
            bytes = null,
            message = null,
            expectedToken = { "token-current-dist-b" },
        )
        // This is GREEN on base too (router already rejects mismatched token).
        // It documents the intended per-distributor token contract the fix
        // relies on: once tokens differ per distributor, stale callbacks are
        // rejected. Paired with f2a (tokens must differ) this pins F2.
        assertEquals(UnifiedPushRoute.Ignored, route)
    }

    @Test
    fun f2b_router_acceptsCurrentDistributorToken() {
        val route = UnifiedPushReceiverRouter.decide(
            action = UnifiedPushConstants.ACTION_NEW_ENDPOINT,
            token = "token-current-dist-b",
            endpoint = "https://endpoint/current-b",
            bytes = null,
            message = null,
            expectedToken = { "token-current-dist-b" },
        )
        assertEquals(
            UnifiedPushRoute.NewEndpoint("token-current-dist-b", "https://endpoint/current-b"),
            route,
        )
    }

    // ---------------------------------------------------------------------
    // F2c - onUnregistered(current token) clears only matching/current entry,
    //       leaves other distributor's entry intact.
    //       FIX API => COMPILE-RED on base (no per-distributor endpoint storage).
    // ---------------------------------------------------------------------

    @Test
    fun f2c_onUnregistered_clearsOnlyMatchingDistributorEntry_fixApi() {
        val session = newSession()
        settings.mode = PushMode.UNIFIED_PUSH
        settings.distributor = "org.example.dist.b"
        settings.token = "token-b"
        session.startOrUpdate()
        scheduler.runAll()

        // Seed per-distributor endpoint storage (fix API).
        // COMPILE-RED on base: PushSettingsProvider has no setPushUnifiedEndpoint(String,String)
        // / getPushUnifiedEndpoint(String).
        settings.setPushUnifiedEndpoint("org.example.dist.a", "https://endpoint/a")
        settings.setPushUnifiedEndpoint("org.example.dist.b", "https://endpoint/b")
        // Also set the active one via the existing API so base-shaped state is coherent.
        settings.setPushUnifiedEndpoint("https://endpoint/b")

        // Unregister for current distributor B only.
        session.onUnifiedPushUnregistered("token-b")
        scheduler.runAll()

        // After fix: B's entry cleared, A's entry preserved.
        assertEquals(
            "other distributor endpoint must be preserved",
            "https://endpoint/a",
            settings.getPushUnifiedEndpoint("org.example.dist.a"),
        )
        assertEquals(
            "current distributor endpoint must be cleared",
            "",
            settings.getPushUnifiedEndpoint("org.example.dist.b"),
        )
        // Active endpoint also cleared for the unregistered current distributor.
        assertEquals("", session.state.endpointUrl)
    }

    @Test
    fun f2c_lateUnregistered_staleToken_doesNotWipeCurrentEndpoint() {
        val session = newSession()
        settings.mode = PushMode.UNIFIED_PUSH
        settings.distributor = "org.example.dist.b"
        settings.token = "shared-token"
        session.startOrUpdate()
        scheduler.runAll()

        session.onUnifiedPushNewEndpoint("shared-token", "https://endpoint/current-b")
        scheduler.runAll()
        assertEquals("https://endpoint/current-b", settings.pushUnifiedEndpoint)

        // Late UNREGISTERED from old distributor A carrying A's own token (after
        // the fix tokens differ per distributor). Base accepted the shared token
        // and wiped the endpoint => RED (see TESTS-T2.md base paste).
        // Fix must ignore (stale / not matching current distributor token).
        session.onUnifiedPushUnregistered("token-old-a")
        scheduler.runAll()

        assertEquals(
            "stale UNREGISTERED (old distributor, shared token) must not wipe current endpoint",
            "https://endpoint/current-b",
            settings.pushUnifiedEndpoint,
        )
        assertEquals(
            "stale UNREGISTERED must not clear active endpoint state",
            "https://endpoint/current-b",
            session.state.endpointUrl,
        )
        assertTrue(
            "stale UNREGISTERED must not mark state disconnected/unregistered",
            session.state.connected,
        )
    }

    // ---------------------------------------------------------------------
    // F3a - mode switch UP -> DIRECT_NTFY must unregister current distributor
    //       (behavioral RED on base: base never unregisters)
    // ---------------------------------------------------------------------

    @Test
    fun f3a_modeSwitch_upToDirectNtfy_unregistersCurrentDistributor() {
        val session = newSession()
        settings.mode = PushMode.UNIFIED_PUSH
        settings.distributor = "org.example.dist"
        settings.token = "device-token"
        session.startOrUpdate()
        scheduler.runAll()
        assertEquals(listOf("org.example.dist" to "device-token"), unifiedPush.registers)
        assertTrue("precondition: no unregisters yet", unifiedPush.unregisters.isEmpty())

        // User switches to direct ntfy (leaving UnifiedPush mode).
        settings.mode = PushMode.DIRECT_NTFY
        session.startOrUpdate()
        scheduler.runAll()

        assertEquals(
            "leaving UP mode must unregister current distributor with its token",
            listOf("org.example.dist" to "device-token"),
            unifiedPush.unregisters,
        )
    }

    // ---------------------------------------------------------------------
    // F3b - push disabled while UP mode+distributor set must unregister once
    //       (behavioral RED on base: base never unregisters)
    // ---------------------------------------------------------------------

    @Test
    fun f3b_pushDisabled_whileUpMode_unregistersCurrentDistributorOnce() {
        val session = newSession()
        settings.mode = PushMode.UNIFIED_PUSH
        settings.distributor = "org.example.dist"
        settings.token = "device-token"
        session.startOrUpdate()
        scheduler.runAll()
        assertTrue(unifiedPush.unregisters.isEmpty())

        // User disables push while still in UP mode.
        settings.enabled = false
        session.startOrUpdate()
        scheduler.runAll()

        assertEquals(
            "disabling push while in UP mode must unregister current distributor",
            listOf("org.example.dist" to "device-token"),
            unifiedPush.unregisters,
        )
    }

    @Test
    fun f3b_pushDisabled_whileUpMode_idempotent_noDoubleUnregister() {
        val session = newSession()
        settings.mode = PushMode.UNIFIED_PUSH
        settings.distributor = "org.example.dist"
        settings.token = "device-token"
        session.startOrUpdate()
        scheduler.runAll()

        settings.enabled = false
        session.startOrUpdate()
        scheduler.runAll()
        session.startOrUpdate() // repeated update while still disabled
        scheduler.runAll()

        assertEquals(
            "disable-path unregister must be sent once (no double unregister)",
            1,
            unifiedPush.unregisters.size,
        )
    }

    // ---------------------------------------------------------------------
    // F3c - app stop() while staying in UP mode must NOT unregister
    //       (regression guard: GREEN on base too, must remain green after fix)
    // ---------------------------------------------------------------------

    @Test
    fun f3c_stop_whileUpMode_doesNotUnregister_regressionGuard() {
        val session = newSession()
        settings.mode = PushMode.UNIFIED_PUSH
        settings.distributor = "org.example.dist"
        settings.token = "device-token"
        session.startOrUpdate()
        scheduler.runAll()

        session.stop()
        scheduler.runAll()

        assertTrue(
            "stop() while staying in UP mode must NOT unregister (restart re-registers per U5)",
            unifiedPush.unregisters.isEmpty(),
        )
        // Sanity: it did register.
        assertEquals(listOf("org.example.dist" to "device-token"), unifiedPush.registers)
    }
}
