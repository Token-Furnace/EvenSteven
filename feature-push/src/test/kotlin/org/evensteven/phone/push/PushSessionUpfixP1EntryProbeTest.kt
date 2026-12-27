package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INDEPENDENT P1 ENTRY-PATH PROBES (WORK #1405-p1): production entry paths of a
 * MESSAGE wake into the armed-switch proof, distinguishing ATTRIBUTED old-route
 * wakes from MISSING-TOKEN legacy wakes while the old distributor still owns a
 * live per-distributor endpoint entry. Fakes mirror SettingsRepository
 * per-distributor semantics (per-pkg entry, legacy mirror only for the current
 * distributor's slot, adopt-once legacy consumption with adopted marker).
 * Read-only probes against the repaired head; no source changes. Observe-asserts
 * x4/x5/x7/x10b reconciled to the residual-repair contract (WORK #1405-residuals):
 * ambiguous missing/blank-token wakes and legacy-collision wakes retain the old
 * route; unarmed stale legacy NEW_ENDPOINT echoes keep the live endpoint.
 */
class PushSessionUpfixP1EntryProbeTest {

    private class P1Settings : PushSettingsProvider {
        var enabled = true
        var mode = PushMode.DIRECT_NTFY
        var distributor = ""
        var endpoint = ""
        var serverUrl = "https://ntfy.example.com"
        var topic = "topic"
        var rfc8599 = false
        var webPushEncrypted = false
        var authToken = ""
        var legacyToken: String? = null
        val tokensByDistributor = mutableMapOf<String, String>()
        val endpointsByDistributor = mutableMapOf<String, String>()
        val adoptedMarkers = mutableMapOf<String, String>()
        var stored: PushSettingsProvider.SwitchPendingState? = null

        override val pushEnabled: Boolean get() = enabled
        override val pushMode: PushMode get() = mode
        override val pushDistributorPackage: String get() = distributor
        override val pushUnifiedEndpoint: String get() = endpoint
        override val pushNtfyServerUrl: String get() = serverUrl
        override val pushNtfyTopic: String get() = topic
        override val pushRfc8599Enabled: Boolean get() = rfc8599
        override val pushWebPushEncrypted: Boolean get() = webPushEncrypted

        override fun getOrCreateToken(): String = getOrCreateToken(distributor.takeIf { it.isNotBlank() } ?: "")

        override fun getOrCreateToken(distributorPackage: String): String {
            val pkg = distributorPackage.takeIf { it.isNotBlank() } ?: return legacyToken ?: "legacy-L"
            val existing = tokensByDistributor[pkg]
            if (!existing.isNullOrBlank()) return existing
            val legacy = legacyToken
            if (!legacy.isNullOrBlank()) {
                // adopt-once: consume the legacy single token, remember it
                legacyToken = null
                tokensByDistributor[pkg] = legacy
                adoptedMarkers[pkg] = legacy
                return legacy
            }
            val fresh = "fresh-$pkg-${tokensByDistributor.size}"
            tokensByDistributor[pkg] = fresh
            return fresh
        }

        override fun getNtfyAuthToken(): String = authToken
        override fun setNtfyAuthToken(token: String) { authToken = token }
        override fun setPushNtfyTopic(topic: String) { this.topic = topic }
        override fun setPushDistributorPackage(packageName: String) { distributor = packageName }
        override fun setPushUnifiedEndpoint(endpoint: String) {
            this.endpoint = endpoint
            if (distributor.isNotBlank()) endpointsByDistributor[distributor] = endpoint
        }
        override fun setPushUnifiedEndpoint(distributorPackage: String, endpoint: String) {
            endpointsByDistributor[distributorPackage] = endpoint
            if (distributorPackage.isNotBlank() && distributorPackage == distributor) {
                this.endpoint = endpoint
            }
        }
        override fun getPushUnifiedEndpoint(distributorPackage: String): String {
            val perPkg = endpointsByDistributor[distributorPackage].orEmpty()
            if (perPkg.isNotBlank()) return perPkg
            // legacy mirror fallback only for the current distributor's slot (SettingsRepository)
            return if (distributorPackage.isNotBlank() && distributorPackage == distributor) endpoint else ""
        }
        override fun removePushToken(distributorPackage: String) {
            tokensByDistributor.remove(distributorPackage)
            adoptedMarkers.remove(distributorPackage)
        }
        override fun tokenAdoptedFromLegacy(distributorPackage: String, token: String): Boolean =
            token.isNotBlank() && token == adoptedMarkers[distributorPackage]

        override fun loadSwitchPending(): PushSettingsProvider.SwitchPendingState? = stored
        override fun saveSwitchPending(state: PushSettingsProvider.SwitchPendingState?) { stored = state }
    }

    private class P1Callbacks : PushWakeCallbacks {
        override fun onWakeSip() {}
        override fun onEndpointChanged(endpoint: String) {}
        override fun startSipService(): Boolean = true
        override fun log(category: String) {}
    }

    private class P1Client(
        val sseUrl: String,
        val authToken: String,
        val onStateChanged: (Boolean, String) -> Unit,
    ) : PushClient {
        override fun start() {}
        override fun stop() {}
        override fun reconnectNow() {}
    }

    private class P1ClientFactory : PushClientFactory {
        override fun create(
            sseUrl: String,
            authToken: String,
            onStateChanged: (Boolean, String) -> Unit,
            onWake: () -> Unit,
            logSink: (String) -> Unit,
        ): PushClient = P1Client(sseUrl, authToken, onStateChanged)
    }

    private class P1Up : PushUnifiedPushOps {
        val registers = mutableListOf<Pair<String, String>>()
        val unregisters = mutableListOf<Pair<String, String>>()
        override fun discoverDistributorPackage(): String = ""
        override fun register(distributorPackage: String, token: String) { registers += distributorPackage to token }
        override fun unregister(distributorPackage: String, token: String) { unregisters += distributorPackage to token }
    }

    private class P1Scheduler : PushScheduler {
        private val tasks = ArrayDeque<() -> Unit>()
        override fun post(block: () -> Unit) { tasks.addLast(block) }
        override fun postDelayed(block: () -> Unit, delayMs: Long) { tasks.addLast(block) }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst()() }
    }

    private class P1WakeLock : PushWakeLock {
        override fun acquireBriefWakeLock() {}
    }

    private class P1Clock : PushClock, PushMonotonicClock {
        override fun nowMs(): Long = 1000L
    }

    private class P1Keys : WebPushKeyProvider {
        override fun getOrCreateKeys(): WebPushCrypto.Keys =
            WebPushCrypto.Keys(ByteArray(0), ByteArray(0), ByteArray(0))
    }

    private class Harness {
        val settings = P1Settings()
        val callbacks = P1Callbacks()
        val unifiedPush = P1Up()
        val factory = P1ClientFactory()
        val scheduler = P1Scheduler()
        val wakeLock = P1WakeLock()
        val clock = P1Clock()
        val elapsed = P1Clock()
        fun session(): PushSession {
            PushBindState.clear()
            return PushSession(
                settings = settings,
                wakeCallbacks = callbacks,
                unifiedPush = unifiedPush,
                clientFactory = factory,
                scheduler = scheduler,
                wakeLock = wakeLock,
                clock = clock,
                webPushKeys = P1Keys(),
                elapsed = elapsed,
                decrypt = { _, _ -> null },
            )
        }
    }

    private fun unregistered(up: P1Up, pkg: String): Boolean = up.unregisters.any { it.first == pkg }

    /** Switch prev->next with old prev's per-distributor entry kept live. */
    private fun armedSwitch(h: Harness, oldEntryLive: Boolean): PushSession {
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "A"; endpoint = "https://dist/A-ep" }
        if (oldEntryLive) h.settings.endpointsByDistributor["A"] = "https://dist/A-ep"
        val session = h.session()
        session.beginDistributorSwitch("A")
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        val tokenB = h.unifiedPush.registers.lastOrNull { it.first == "B" }?.second ?: "token-B"
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/B-ep")
        h.scheduler.runAll()
        return session
    }

    // ------------------------------------------------------------------
    // X1 attributed old-route wake (old distributor's own broadcast token),
    // old entry live: MUST NOT retire the old route (H1 contract).
    // ------------------------------------------------------------------
    @Test
    fun x1_attributedOldRouteWake_liveEntry_noRetire() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        val tokenA = h.settings.getOrCreateToken("A")
        assertFalse("pre: A still registered", unregistered(h.unifiedPush, "A"))
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenA)
        h.scheduler.runAll()
        assertFalse(
            "attributed old-route wake must never retire the old route (H1)",
            unregistered(h.unifiedPush, "A"),
        )
        assertEquals("old entry still live", "https://dist/A-ep", h.settings.getPushUnifiedEndpoint("A"))
    }

    // ------------------------------------------------------------------
    // X2 attributed current-distributor wake: fresh proof through current
    // completes the switch (retire old route once).
    // ------------------------------------------------------------------
    @Test
    fun x2_attributedCurrentWake_retiresOldRoute() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        val tokenB = h.settings.getOrCreateToken("B")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB)
        h.scheduler.runAll()
        assertTrue("attributed current-distributor wake completes the switch", unregistered(h.unifiedPush, "A"))
        assertEquals("A entry cleared on retire", "", h.settings.getPushUnifiedEndpoint("A"))
        assertEquals("B entry kept", "https://dist/B-ep", h.settings.getPushUnifiedEndpoint("B"))
    }

    // ------------------------------------------------------------------
    // X3 attributed third-party wake: never proofs.
    // ------------------------------------------------------------------
    @Test
    fun x3_attributedThirdPartyWake_noRetire() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, "token-C-foreign")
        h.scheduler.runAll()
        assertFalse("third-party attributed wake must not retire", unregistered(h.unifiedPush, "A"))
    }

    // ------------------------------------------------------------------
    // X4 missing-token legacy wake (null), old entry live: observe verdict.
    // ------------------------------------------------------------------
    @Test
    fun x4_missingTokenNullWake_liveEntry_observe() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        // residual (a) repair: ambiguous evidence retains the old route
        assertFalse(
            "unattributed wake with live old entry must retain the old route (residual (a))",
            unregistered(h.unifiedPush, "A"),
        )
        assertEquals("old entry still live", "https://dist/A-ep", h.settings.getPushUnifiedEndpoint("A"))
    }

    // ------------------------------------------------------------------
    // X5 missing-token legacy wake blank "" (receiver orEmpty): same verdict.
    // ------------------------------------------------------------------
    @Test
    fun x5_missingTokenBlankWake_liveEntry_observe() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, "")
        h.scheduler.runAll()
        assertFalse("blank-token wake retains old route (residual (a))", unregistered(h.unifiedPush, "A"))
    }

    // ------------------------------------------------------------------
    // X6 missing-token legacy wake, old entry blank/cleared, no trusted flags:
    // must NOT retire (f1 pin shape).
    // ------------------------------------------------------------------
    @Test
    fun x6_missingTokenWake_blankEntry_noRetire() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = false)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertFalse("unattributed wake with blank old entry must not retire", unregistered(h.unifiedPush, "A"))
    }

    // ------------------------------------------------------------------
    // X7 migration window adopt-once collision: old A pre-migration registered
    // with legacy L; B adopted L. Old A's stale MESSAGE carrying L: observe.
    // ------------------------------------------------------------------
    @Test
    fun x7_legacyCollisionStaleOldMessage_observe() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "A"; endpoint = "https://dist/A-ep" }
        h.settings.legacyToken = "legacy-L"
        h.settings.endpointsByDistributor["A"] = "https://dist/A-ep"
        h.settings.tokensByDistributor["A"] = "legacy-L" // pre-migration registration of A with L
        val session = h.session()
        session.beginDistributorSwitch("A")
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        assertEquals("B adopted legacy adopt-once", "legacy-L", h.settings.getOrCreateToken("B"))
        val tokenB = h.unifiedPush.registers.lastOrNull { it.first == "B" }?.second ?: "legacy-L"
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/B-ep")
        h.scheduler.runAll()
        assertFalse("pre: A still registered", unregistered(h.unifiedPush, "A"))
        // stale old-route MESSAGE from pre-migration A carrying the shared legacy token
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, "legacy-L")
        h.scheduler.runAll()
        // residual (b) repair: legacy-collision wake must never retire prematurely
        assertFalse(
            "legacy-collision old-route wake must never retire the old route prematurely (residual (b))",
            unregistered(h.unifiedPush, "A"),
        )
        assertEquals("old entry still live", "https://dist/A-ep", h.settings.getPushUnifiedEndpoint("A"))
        assertEquals("B endpoint kept", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
    }

    // ------------------------------------------------------------------
    // X8 stale-callback sweep (distinct tokens): stale old-distributor echoes
    // must neither retire the old route nor disable the armed proof.
    // ------------------------------------------------------------------
    @Test
    fun x8_staleEchoSweep_distinctTokens_noPrematureRetire_proofIntact() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        val tokenA = h.settings.getOrCreateToken("A")
        session.onUnifiedPushUnregistered(tokenA) // stale old-A echo, distinct token
        h.scheduler.runAll()
        session.onUnifiedPushNewEndpoint(tokenA, "https://dist/stale-a")
        h.scheduler.runAll()
        session.onUnifiedPushRegistrationFailed(tokenA)
        h.scheduler.runAll()
        assertFalse("stale distinct-token echoes must not retire A", unregistered(h.unifiedPush, "A"))
        assertEquals("new endpoint kept", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        // proof still intact: attributed current wake completes switch afterwards
        val tokenB = h.settings.getOrCreateToken("B")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB)
        h.scheduler.runAll()
        assertTrue("proof intact after stale echoes", unregistered(h.unifiedPush, "A"))
    }

    // ------------------------------------------------------------------
    // X9 stale old-route attributed wake does not consume/disable the proof.
    // ------------------------------------------------------------------
    @Test
    fun x9_staleOldRouteWakeThenFreshCurrentWake_retiresOnce() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        val tokenA = h.settings.getOrCreateToken("A")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenA)
        h.scheduler.runAll()
        assertFalse("stale old-route wake alone keeps A", unregistered(h.unifiedPush, "A"))
        val tokenB = h.settings.getOrCreateToken("B")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB)
        h.scheduler.runAll()
        assertTrue("fresh attributed current wake still completes switch", unregistered(h.unifiedPush, "A"))
    }

    // ------------------------------------------------------------------
    // X10 legacy-adopted stale echoes (collision window) ARMED switch: the H5
    // matched-armed guard ignores stale echoes; endpoint kept, no premature
    // retire, switch not armed by stale endpoint.
    // ------------------------------------------------------------------
    @Test
    fun x10_legacyCollisionStaleEchoes_armed_ignored_endpointKept() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "A"; endpoint = "https://dist/A-ep" }
        h.settings.legacyToken = "legacy-L"
        h.settings.endpointsByDistributor["A"] = "https://dist/A-ep"
        h.settings.tokensByDistributor["A"] = "legacy-L"
        val session = h.session()
        session.beginDistributorSwitch("A")
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/B-ep")
        h.scheduler.runAll()
        assertEquals("https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        session.onUnifiedPushUnregistered("legacy-L") // stale old-A echo sharing legacy L
        h.scheduler.runAll()
        assertEquals("stale legacy UNREGISTERED keeps endpoint", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/stale-old-a") // stale echo would move live endpoint of matched-armed switch
        h.scheduler.runAll()
        assertEquals("stale legacy NEW_ENDPOINT keeps endpoint (matched-armed guard)", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        session.onUnifiedPushRegistrationFailed("legacy-L")
        h.scheduler.runAll()
        assertFalse("no premature retire from stale echoes", unregistered(h.unifiedPush, "A"))
        assertTrue("connected stays", session.state.connected)
    }

    // ------------------------------------------------------------------
    // X10b UNARMED migration window: stale legacy NEW_ENDPOINT echo clobber
    // observation (H5 matched-armed guard dormant outside a switch).
    // ------------------------------------------------------------------
    @Test
    fun x10b_legacyCollisionStaleNewEndpoint_unarmed_observe() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "B"; endpoint = "" }
        h.settings.legacyToken = "legacy-L"
        val session = h.session()
        session.startOrUpdate()
        h.scheduler.runAll()
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/B-ep")
        h.scheduler.runAll()
        assertEquals("https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        session.onUnifiedPushUnregistered("legacy-L")
        h.scheduler.runAll()
        assertEquals("stale legacy UNREGISTERED keeps endpoint (unarmed too)", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/stale-old-a")
        h.scheduler.runAll()
        // residual (c) repair: unarmed stale legacy NEW_ENDPOINT echo must not clobber
        assertEquals(
            "unarmed stale legacy NEW_ENDPOINT echo must keep the live endpoint (residual (c))",
            "https://dist/B-ep",
            h.settings.pushUnifiedEndpoint,
        )
    }
}
