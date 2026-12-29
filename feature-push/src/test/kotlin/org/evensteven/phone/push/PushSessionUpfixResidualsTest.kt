package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RESIDUALS REPAIR (WORK #1405-residuals): the four residuals (a)-(d) pinned as
 * FIXED behaviour at the production entry paths, RED-before-GREEN at head
 * 22c421a23f (the residuals are present there) and GREEN after the repair.
 *
 *  (a) missing/blank-token legacy wake with live old entry must RETAIN the old
 *      route (never retire prematurely on ambiguous evidence);
 *  (b) legacy adopt-once collision MESSAGE(L) (old distributor's stale echo
 *      carrying the shared pre-migration token) must never complete the proof
 *      and never retire the old route prematurely;
 *  (c) unarmed legacy-collision NEW_ENDPOINT echo must not clobber the live
 *      endpoint (stale-endpoint-overwrite);
 *  (d) valid current proof preserved: attributed current-distributor wake still
 *      retires; legacy delivery recovery (re-mint re-registration / re-delivery
 *      re-arm flag / restore / late-begin / encrypted trusted windows) still
 *      completes the switch.
 */
class PushSessionUpfixResidualsTest {

    private class RSettings : PushSettingsProvider {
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

    private class RCallbacks : PushWakeCallbacks {
        override fun onWakeSip() {}
        override fun onEndpointChanged(endpoint: String) {}
        override fun startSipService(): Boolean = true
        override fun log(category: String) {}
    }

    private class RClient(
        val sseUrl: String,
        val authToken: String,
        val onStateChanged: (Boolean, String) -> Unit,
    ) : PushClient {
        override fun start() {}
        override fun stop() {}
        override fun reconnectNow() {}
    }

    private class RClientFactory : PushClientFactory {
        override fun create(
            sseUrl: String,
            authToken: String,
            onStateChanged: (Boolean, String) -> Unit,
            onWake: () -> Unit,
            logSink: (String) -> Unit,
        ): PushClient = RClient(sseUrl, authToken, onStateChanged)
    }

    private class RUp : PushUnifiedPushOps {
        val registers = mutableListOf<Pair<String, String>>()
        val unregisters = mutableListOf<Pair<String, String>>()
        override fun discoverDistributorPackage(): String = ""
        override fun register(distributorPackage: String, token: String) { registers += distributorPackage to token }
        override fun unregister(distributorPackage: String, token: String) { unregisters += distributorPackage to token }
    }

    private class RScheduler : PushScheduler {
        private val tasks = ArrayDeque<() -> Unit>()
        override fun post(block: () -> Unit) { tasks.addLast(block) }
        override fun postDelayed(block: () -> Unit, delayMs: Long) { tasks.addLast(block) }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst()() }
    }

    private class RWakeLock : PushWakeLock {
        override fun acquireBriefWakeLock() {}
    }

    private class RClock : PushClock, PushMonotonicClock {
        override fun nowMs(): Long = 1000L
    }

    private class RKeys : WebPushKeyProvider {
        override fun getOrCreateKeys(): WebPushCrypto.Keys =
            WebPushCrypto.Keys(ByteArray(0), ByteArray(0), ByteArray(0))
    }

    private class Harness {
        val settings = RSettings()
        val callbacks = RCallbacks()
        val unifiedPush = RUp()
        val factory = RClientFactory()
        val scheduler = RScheduler()
        val wakeLock = RWakeLock()
        val clock = RClock()
        val elapsed = RClock()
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
                webPushKeys = RKeys(),
                elapsed = elapsed,
                decrypt = { _, _ -> null },
            )
        }
    }

    private fun unregistered(up: RUp, pkg: String): Boolean = up.unregisters.any { it.first == pkg }

    /** Switch prev->next armed, old prev per-distributor entry optionally live. */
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

    // ==================================================================
    // (a) missing/blank-token legacy wake with live old entry: RETAIN old route
    // ==================================================================

    @Test
    fun a_x4_missingTokenNullWake_liveEntry_retainOldRoute() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        assertFalse("pre: A still registered", unregistered(h.unifiedPush, "A"))
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE) // null token: sender unknowable
        h.scheduler.runAll()
        assertFalse(
            "missing-token legacy wake must retain the old route (ambiguous evidence)",
            unregistered(h.unifiedPush, "A"),
        )
        assertEquals("old entry still live", "https://dist/A-ep", h.settings.getPushUnifiedEndpoint("A"))
        assertEquals("B endpoint kept", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        // proof not consumed: attributed current wake still completes the switch
        val tokenB = h.settings.getOrCreateToken("B")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB)
        h.scheduler.runAll()
        assertTrue("attributed current wake still retires after blocked unattributed wake", unregistered(h.unifiedPush, "A"))
    }

    @Test
    fun a_x5_blankTokenWake_liveEntry_retainOldRoute() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, "") // receiver orEmpty blank
        h.scheduler.runAll()
        assertFalse(
            "blank-token legacy wake must retain the old route (ambiguous evidence)",
            unregistered(h.unifiedPush, "A"),
        )
        assertEquals("old entry still live", "https://dist/A-ep", h.settings.getPushUnifiedEndpoint("A"))
    }

    // ==================================================================
    // (b) legacy adopt-once collision MESSAGE(L): never retire prematurely
    // ==================================================================

    @Test
    fun b_x7_legacyCollisionStaleOldMessage_retainOldRoute() {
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
        assertFalse(
            "legacy-collision old-route wake must never retire the old route prematurely",
            unregistered(h.unifiedPush, "A"),
        )
        assertEquals("old entry still live", "https://dist/A-ep", h.settings.getPushUnifiedEndpoint("A"))
        assertEquals("B endpoint kept", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        assertTrue("connected stays", session.state.connected)
        // B's own genuine collision-token delivery also defers (safe direction) until
        // distinctness is restored; old route kept, switch still armed for recovery.
        assertTrue("switch still armed", h.settings.stored?.target == "B")
    }

    // ==================================================================
    // (c) unarmed legacy-collision NEW_ENDPOINT echo: no stale-endpoint-overwrite
    // ==================================================================

    @Test
    fun c_x10b_unarmedStaleLegacyNewEndpoint_keepsLiveEndpoint() {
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
        // hostile: stale NEW_ENDPOINT from old A carrying the shared legacy token, unarmed window
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/stale-old-a")
        h.scheduler.runAll()
        assertEquals(
            "unarmed stale legacy-token NEW_ENDPOINT echo must not clobber the live endpoint",
            "https://dist/B-ep",
            h.settings.pushUnifiedEndpoint,
        )
        assertEquals(
            "stale echo must not publish the stale endpoint as active",
            "https://dist/B-ep",
            session.state.endpointUrl,
        )
        assertEquals("B entry kept", "https://dist/B-ep", h.settings.getPushUnifiedEndpoint("B"))
        // legit same-endpoint re-delivery still lands (no move) and fresh-token
        // registrations are unaffected afterwards
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/B-ep")
        h.scheduler.runAll()
        assertEquals("same-endpoint re-delivery kept", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
    }

    @Test
    fun c_unarmedStaleLegacyNewEndpoint_differentLiveEntry_notClobberedPerDistributor() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "B"; endpoint = "https://dist/B-ep" }
        h.settings.legacyToken = "legacy-L"
        h.settings.endpointsByDistributor["B"] = "https://dist/B-ep"
        val session = h.session()
        session.startOrUpdate()
        h.scheduler.runAll()
        // current distributor's own registration echo lands first (same endpoint)
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/B-ep")
        h.scheduler.runAll()
        assertEquals("live endpoint kept", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/stale-old-a")
        h.scheduler.runAll()
        assertEquals(
            "unarmed stale legacy echo must not overwrite live endpoint elsewhere",
            "https://dist/B-ep",
            h.settings.pushUnifiedEndpoint,
        )
        assertEquals("B per-distributor entry kept", "https://dist/B-ep", h.settings.getPushUnifiedEndpoint("B"))
    }

    // ==================================================================
    // (d) valid current proof preserved + legacy delivery recovery explicitly
    // ==================================================================

    @Test
    fun d_attributedCurrentWake_stillRetires_positiveControl() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        val tokenB = h.settings.getOrCreateToken("B")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB)
        h.scheduler.runAll()
        assertTrue("attributed current-distributor wake completes the switch", unregistered(h.unifiedPush, "A"))
        assertEquals("A entry cleared on retire", "", h.settings.getPushUnifiedEndpoint("A"))
        assertEquals("B entry kept", "https://dist/B-ep", h.settings.getPushUnifiedEndpoint("B"))
    }

    @Test
    fun d_attributedOldRouteWake_noRetire_positiveControl() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        val tokenA = h.settings.getOrCreateToken("A")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenA)
        h.scheduler.runAll()
        assertFalse("attributed old-route wake must never retire", unregistered(h.unifiedPush, "A"))
    }

    @Test
    fun d_blankOldEntryUnattributedWake_noRetire_positiveControl() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = false)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertFalse("unattributed wake with blank old entry must not retire", unregistered(h.unifiedPush, "A"))
    }

    @Test
    fun d_thirdPartyTokenWake_noRetire_positiveControl() {
        val h = Harness()
        val session = armedSwitch(h, oldEntryLive = true)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, "token-C-foreign")
        h.scheduler.runAll()
        assertFalse("third-party attributed wake must not retire", unregistered(h.unifiedPush, "A"))
    }

    @Test
    fun d_remintRecovery_completesSwitchAfterCollisionBlock() {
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
        assertEquals("legacy-L", h.settings.getOrCreateToken("B"))
        val tokenB = h.unifiedPush.registers.lastOrNull { it.first == "B" }?.second ?: "legacy-L"
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/B-ep")
        h.scheduler.runAll()
        // stale old-A collision wake blocked
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, "legacy-L")
        h.scheduler.runAll()
        assertFalse("collision wake blocked, old route kept", unregistered(h.unifiedPush, "A"))
        // recovery: B re-mints a distinct token (adopted marker cleared), re-registers,
        // re-delivers; attributed fresh-token wake completes the switch (valid current proof)
        h.settings.removePushToken("B")
        val tokenB2 = h.settings.getOrCreateToken("B")
        assertFalse("re-mint restores token distinctness", tokenAdopted(h.settings, "B", tokenB2))
        session.onUnifiedPushNewEndpoint(tokenB2, "https://dist/B-ep2")
        h.scheduler.runAll()
        assertEquals("https://dist/B-ep2", h.settings.pushUnifiedEndpoint)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB2)
        h.scheduler.runAll()
        assertTrue("re-mint recovery: attributed fresh-token wake completes switch", unregistered(h.unifiedPush, "A"))
        assertEquals("A entry cleared on retire", "", h.settings.getPushUnifiedEndpoint("A"))
    }

    @Test
    fun d_redeliveryFlagRecovery_completesSwitchAfterCollisionBlock() {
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
        assertEquals("legacy-L", h.settings.getOrCreateToken("B"))
        val tokenB = h.unifiedPush.registers.lastOrNull { it.first == "B" }?.second ?: "legacy-L"
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/B-ep")
        h.scheduler.runAll()
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, "legacy-L")
        h.scheduler.runAll()
        assertFalse("collision wake blocked, old route kept", unregistered(h.unifiedPush, "A"))
        // recovery: current distributor re-delivers its endpoint while armed ->
        // switchReDelivered trusted window; the legacy delivery then completes the switch
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/B-ep")
        h.scheduler.runAll()
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE) // unattributed legacy delivery
        h.scheduler.runAll()
        assertTrue(
            "re-delivery flag recovery: legacy delivery completes the switch",
            unregistered(h.unifiedPush, "A"),
        )
    }

    @Test
    fun d_trustedWindowsStillProof_positiveControls() {
        // encrypted Web Push trusted window
        val h1 = Harness()
        h1.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "A"; endpoint = "https://dist/A-ep" }
        h1.settings.webPushEncrypted = true
        val s1 = h1.session()
        s1.beginDistributorSwitch("A")
        h1.settings.setPushDistributorPackage("B")
        s1.startOrUpdate()
        h1.scheduler.runAll()
        val tB = h1.unifiedPush.registers.lastOrNull { it.first == "B" }?.second ?: "token-B"
        s1.onUnifiedPushNewEndpoint(tB, "https://dist/B-ep")
        h1.scheduler.runAll()
        s1.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h1.scheduler.runAll()
        assertTrue("encrypted trusted window proofs unattributed wake", unregistered(h1.unifiedPush, "A"))

        // late-begin re-arm trusted window
        val h2 = Harness()
        h2.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "A"; endpoint = "https://dist/A-ep" }
        val s2 = h2.session()
        h2.settings.setPushDistributorPackage("B")
        s2.startOrUpdate()
        h2.scheduler.runAll()
        val tB2 = h2.unifiedPush.registers.lastOrNull { it.first == "B" }?.second ?: "token-B"
        s2.onUnifiedPushNewEndpoint(tB2, "https://dist/B-ep")
        h2.scheduler.runAll()
        s2.beginDistributorSwitch("A")
        h2.scheduler.runAll()
        s2.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h2.scheduler.runAll()
        assertTrue("late-begin re-arm trusted window proofs", unregistered(h2.unifiedPush, "A"))

        // same-device crash-resume restore trusted window
        val h3 = Harness()
        h3.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "A"; endpoint = "https://dist/A-ep" }
        val s3 = h3.session()
        s3.beginDistributorSwitch("A")
        h3.settings.setPushDistributorPackage("B")
        s3.startOrUpdate()
        h3.scheduler.runAll()
        val tB3 = h3.unifiedPush.registers.lastOrNull { it.first == "B" }?.second ?: "token-B"
        s3.onUnifiedPushNewEndpoint(tB3, "https://dist/B-ep")
        h3.scheduler.runAll()
        val s3b = h3.session() // recreated over same store: switchRestored
        s3b.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h3.scheduler.runAll()
        assertTrue("restore trusted window proofs unattributed wake", unregistered(h3.unifiedPush, "A"))
    }

    private fun tokenAdopted(st: RSettings, pkg: String, token: String): Boolean =
        st.tokenAdoptedFromLegacy(pkg, token)
}
