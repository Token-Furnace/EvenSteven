package org.evensteven.phone.push

import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEAT B2 ADVERSARIAL pass on PR #1405 (head upfix/fix-unifiedpush-switch-faults
 * @00e65d1b3b70afc14e0c0060a9c948508f9d97e9, rebased diff base main 3802296b).
 *
 * Hostile sequences against the three repaired faults, beyond the author's own
 * PushSessionUpfixRepairTest acceptance lines:
 *  - F1 double-switch mid-proof / stale callback race / proof attribution /
 *    current-distributor UNREGISTERED mid-switch / late begin / backup-restore
 *    resurrection;
 *  - F2 legacy adopt-once token collision stale-ignored + per-distributor entries;
 *  - F3 leave-while-switching / stop-in-UP / rapid toggle once-per-leave.
 *
 * Every test pins the WANTED adversarial contract; a failure is a hole in the
 * head (see FINDINGS-blk905-b2.md verdict per scope).
 */
class PushSessionUpfixAdversarialTest {

    // ------------------------------------------------------------------
    // self-contained fakes (do not touch PushSessionFakes.kt)
    // ------------------------------------------------------------------

    private class AdvSettings : PushSettingsProvider {
        var enabled = true
        var mode = PushMode.DIRECT_NTFY
        var distributor = ""
        var endpoint = ""
        var serverUrl = "https://ntfy.example.com"
        var topic = "topic"
        var rfc8599 = false
        var webPushEncrypted = false
        var authToken = ""
        /** Pre-migration single legacy token, adopt-once like SettingsRepository.getOrCreatePushToken. */
        var legacyToken: String? = null
        val setDistributors = mutableListOf<String>()
        val setEndpoints = mutableListOf<String>()
        val setTopics = mutableListOf<String>()
        val tokensByDistributor = mutableMapOf<String, String>()
        val endpointsByDistributor = mutableMapOf<String, String>()
        var stored: PushSettingsProvider.SwitchPendingState? = null
        val savedSwitchPending = mutableListOf<PushSettingsProvider.SwitchPendingState?>()

        override val pushEnabled: Boolean get() = enabled
        override val pushMode: PushMode get() = mode
        override val pushDistributorPackage: String get() = distributor
        override val pushUnifiedEndpoint: String get() = endpoint
        override val pushNtfyServerUrl: String get() = serverUrl
        override val pushNtfyTopic: String get() = topic
        override val pushRfc8599Enabled: Boolean get() = rfc8599
        override val pushWebPushEncrypted: Boolean get() = webPushEncrypted

        override fun getOrCreateToken(): String {
            val pkg = distributor.takeIf { it.isNotBlank() }
            return if (pkg != null) getOrCreateToken(pkg) else (legacyToken ?: "legacy-L")
        }

        override fun getOrCreateToken(distributorPackage: String): String =
            tokensByDistributor.getOrPut(distributorPackage) {
                val legacy = legacyToken
                if (legacy != null) {
                    legacyToken = null
                    legacy
                } else {
                    "fresh-${distributorPackage}-${tokensByDistributor.size}"
                }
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
            if (distributor.isNotBlank()) endpointsByDistributor[distributor] = endpoint
        }
        override fun setPushUnifiedEndpoint(distributorPackage: String, endpoint: String) {
            endpointsByDistributor[distributorPackage] = endpoint
            if (distributorPackage.isNotBlank() && distributorPackage == distributor) {
                this.endpoint = endpoint
                setEndpoints += endpoint
            }
        }
        override fun getPushUnifiedEndpoint(distributorPackage: String): String =
            endpointsByDistributor[distributorPackage].orEmpty()
        override fun removePushToken(distributorPackage: String) {
            tokensByDistributor.remove(distributorPackage)
        }
        override fun setPushNtfyTopic(topic: String) {
            this.topic = topic
            setTopics += topic
        }
        override fun loadSwitchPending(): PushSettingsProvider.SwitchPendingState? = stored
        override fun saveSwitchPending(state: PushSettingsProvider.SwitchPendingState?) {
            stored = state
            savedSwitchPending += state
        }
    }

    private class AdvCallbacks : PushWakeCallbacks {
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

    private class AdvClient(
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

    private class AdvClientFactory : PushClientFactory {
        val created = mutableListOf<AdvClient>()
        override fun create(
            sseUrl: String,
            authToken: String,
            onStateChanged: (Boolean, String) -> Unit,
            onWake: () -> Unit,
            logSink: (String) -> Unit,
        ): PushClient = AdvClient(sseUrl, authToken, onStateChanged).also { created += it }
    }

    private class AdvUnifiedPush : PushUnifiedPushOps {
        var discovered = ""
        val registers = mutableListOf<Pair<String, String>>()
        val unregisters = mutableListOf<Pair<String, String>>()
        override fun discoverDistributorPackage(): String = discovered
        override fun register(distributorPackage: String, token: String) { registers += distributorPackage to token }
        override fun unregister(distributorPackage: String, token: String) { unregisters += distributorPackage to token }
    }

    private class AdvScheduler : PushScheduler {
        private val tasks = ArrayDeque<() -> Unit>()
        val delayed = mutableListOf<Pair<Long, () -> Unit>>()
        override fun post(block: () -> Unit) { tasks.addLast(block) }
        override fun postDelayed(block: () -> Unit, delayMs: Long) { delayed += delayMs to block }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst()() }
        fun fireDelayed() { while (delayed.isNotEmpty()) { val (_, b) = delayed.removeFirst(); b() } }
    }

    private class AdvWakeLock : PushWakeLock {
        var acquisitions = 0
        override fun acquireBriefWakeLock() { acquisitions++ }
    }

    private class AdvClock(private var now: Long = 1_000L) : PushClock, PushMonotonicClock {
        override fun nowMs(): Long = now
    }

    private class AdvKeys : WebPushKeyProvider {
        override fun getOrCreateKeys(): WebPushCrypto.Keys =
            WebPushCrypto.Keys(ByteArray(0), ByteArray(0), ByteArray(0))
    }

    private class Harness {
        val settings = AdvSettings()
        val callbacks = AdvCallbacks()
        val unifiedPush = AdvUnifiedPush()
        val factory = AdvClientFactory()
        val scheduler = AdvScheduler()
        val wakeLock = AdvWakeLock()
        val clock = AdvClock()
        val elapsed = AdvClock()
        var decrypt: ((ByteArray, WebPushCrypto.Keys) -> ByteArray?)? = null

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
                webPushKeys = AdvKeys(),
                elapsed = elapsed,
                decrypt = decrypt ?: { _, _ -> null },
            )
        }
    }

    private fun tokenFor(registers: List<Pair<String, String>>, pkg: String): String =
        registers.lastOrNull { it.first == pkg }?.second ?: "device-token"

    private fun unregistered(up: AdvUnifiedPush, pkg: String): Boolean =
        up.unregisters.any { it.first == pkg }

    /** Switch prev->next: begin, save next, startOrUpdate (UI onSave replica). */
    private fun switchTo(h: Harness, session: PushSession, prev: String, next: String) {
        session.beginDistributorSwitch(prev)
        h.settings.setPushDistributorPackage(next)
        session.startOrUpdate()
        h.scheduler.runAll()
    }

    /** Endpoint callback for `next` as the distributor would send it (latest registration token). */
    private fun endpointFor(h: Harness, session: PushSession, next: String, ep: String) {
        val token = tokenFor(h.unifiedPush.registers, next)
        session.onUnifiedPushNewEndpoint(token, ep)
        h.scheduler.runAll()
    }

    private fun armedAbc(h: Harness): PushSession {
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "A"; endpoint = "https://dist/A-ep" }
        val session = h.session()
        switchTo(h, session, "A", "B")
        endpointFor(h, session, "B", "https://dist/B-ep")
        h.scheduler.runAll()
        return session
    }

    // ==================================================================
    // F1 hostile: double-switch mid-proof
    // ==================================================================

    @Test
    fun f1_doubleSwitchMidProof_staleArmedMessage_keepsOldRoute() {
        val h = Harness()
        val session = armedAbc(h)
        assertFalse("endpoint alone keeps A", unregistered(h.unifiedPush, "A"))

        // hostile: user double-switches (re-selects B) mid-proof before any message
        session.beginDistributorSwitch("B")
        h.scheduler.runAll()

        // stale armed epoch message through B must NOT retire (epoch invalidated)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertFalse("stale-epoch proof must not retire A", unregistered(h.unifiedPush, "A"))
        assertFalse("stale-epoch proof must not retire B (current)", unregistered(h.unifiedPush, "B"))
        assertEquals("old route endpoint intact", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
    }

    @Test
    fun f1_doubleSwitchMidProof_rearmThenFreshProof_retiresSuperseded() {
        val h = Harness()
        val session = armedAbc(h)

        session.beginDistributorSwitch("B") // double-switch mid-proof
        h.scheduler.runAll()
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE) // stale epoch: must not retire
        h.scheduler.runAll()
        assertFalse("stale proof keeps A", unregistered(h.unifiedPush, "A"))

        // distributor re-delivers NEW_ENDPOINT (re-arm on current epoch)
        val tokenB = tokenFor(h.unifiedPush.registers, "B")
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/B-ep2")
        h.scheduler.runAll()
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertTrue("re-armed fresh proof retires A", unregistered(h.unifiedPush, "A"))
        assertFalse(
            "current B never unregisters itself while current",
            unregistered(h.unifiedPush, "B") && h.settings.pushDistributorPackage == "B",
        )
    }

    // ==================================================================
    // F1 hostile: proof attribution (old-route message during armed window)
    // ==================================================================

    @Test
    fun f1_oldRouteMessageDuringArmedWindow_mustNotCompleteProof() {
        val h = Harness()
        val session = armedAbc(h)
        assertFalse(unregistered(h.unifiedPush, "A"))

        // old distributor A is still registered (retire pending) and its route is
        // live; a wake message arriving through A's old endpoint must NOT count as
        // the fresh inbound proof through current distributor B.
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertFalse(
            "old-route message must not complete the switch proof (attribution hole)",
            unregistered(h.unifiedPush, "A"),
        )
    }

    // ==================================================================
    // F1 hostile: current-distributor UNREGISTERED mid-switch
    // ==================================================================

    @Test
    fun f1_currentDistributorUnregisteredMidSwitch_abortsPendingSwitch() {
        val h = Harness()
        val session = armedAbc(h)
        assertFalse(unregistered(h.unifiedPush, "A"))

        // hostile: current distributor B unregisters mid-switch (endpoint revoked)
        val tokenB = tokenFor(h.unifiedPush.registers, "B")
        session.onUnifiedPushUnregistered(tokenB)
        h.scheduler.runAll()
        assertEquals("B endpoint wiped by its own UNREGISTERED", "", h.settings.pushUnifiedEndpoint)

        // stale armed arm + any inbound message must not retire old A while B is unregistered
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertFalse(
            "pending switch must abort on current-distributor UNREGISTERED; old A kept",
            unregistered(h.unifiedPush, "A"),
        )
    }

    // ==================================================================
    // F1 hostile: late begin after endpoint already received
    // ==================================================================

    @Test
    fun f1_lateBeginAfterEndpointReceived_freshProofStillRetiresOld() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "A"; endpoint = "https://dist/A-ep" }
        val session = h.session()
        // UI race: new distributor B registered + endpoint arrived BEFORE begin(prev)
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        endpointFor(h, session, "B", "https://dist/B-ep")

        session.beginDistributorSwitch("A") // late begin: switch begun, pending retire recorded
        h.scheduler.runAll()
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE) // fresh inbound through current B
        h.scheduler.runAll()
        assertTrue(
            "switch begun late still completes on fresh proof through current distributor",
            unregistered(h.unifiedPush, "A"),
        )
    }

    // ==================================================================
    // F1 hostile: restore-across-switch (backup/prefs restore resurrection)
    // ==================================================================

    @Test
    fun f1_backupRestoreStalePending_noResurrectionOnUnrelatedMessage() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "B"; endpoint = "https://dist/B-ep" }
        // backup restore brings a stale pending switch from another device/older backup
        h.settings.stored = PushSettingsProvider.SwitchPendingState(
            distributors = listOf("A"),
            target = "B",
            epoch = 7,
            endpointReceived = true,
            armEpoch = 7,
        )
        val session = h.session() // init restores blindly
        h.scheduler.runAll()

        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE) // unrelated inbound
        h.scheduler.runAll()
        assertFalse(
            "restored stale pending must not resurrect a retire on an unrelated message",
            unregistered(h.unifiedPush, "A"),
        )
    }

    @Test
    fun f1_persistedPendingSurvivesProcessDeath_completesOnFreshProof() {
        val h = Harness()
        val session = armedAbc(h)
        assertFalse(unregistered(h.unifiedPush, "A"))
        assertTrue("pending persisted at arm", h.settings.savedSwitchPending.lastOrNull()?.target == "B")

        // process death: recreate over the same store
        val session2 = h.session()
        h.scheduler.runAll()
        session2.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertTrue("recreated session completes switch on fresh proof", unregistered(h.unifiedPush, "A"))
    }

    // ==================================================================
    // F1 hostile: generic wake / cancel / decrypt-fail never proof
    // ==================================================================

    @Test
    fun f1_genericWake_neverCompletesProof() {
        val h = Harness()
        val session = armedAbc(h)
        session.handleIncomingPushWake() // TEST button / provider wake / direct-ntfy SSE wake
        h.scheduler.runAll()
        assertFalse("generic wake no proof", unregistered(h.unifiedPush, "A"))
        session.deliverWake()
        h.scheduler.runAll()
        assertFalse("provider deliverWake no proof", unregistered(h.unifiedPush, "A"))
    }

    @Test
    fun f1_decryptFailInbound_neverCompletesProof() {
        val h = Harness()
        h.settings.webPushEncrypted = true
        h.decrypt = { _, _ -> null }
        val session = armedAbc(h)
        session.handleUnifiedPushMessage(ByteArray(4) { 1 })
        h.scheduler.runAll()
        assertFalse("decrypt-fail no proof", unregistered(h.unifiedPush, "A"))
    }

    @Test
    fun f1_cancelInbound_neverCompletesProof() {
        val h = Harness()
        h.settings.webPushEncrypted = true
        h.decrypt = { bytes, _ -> bytes }
        val session = armedAbc(h)
        session.handleUnifiedPushMessage("{\"type\":\"cancel\"}".toByteArray(StandardCharsets.UTF_8))
        h.scheduler.runAll()
        assertFalse("cancel no proof", unregistered(h.unifiedPush, "A"))
    }

    @Test
    fun f1_freshMessageWakeProofsEvenEncrypted() {
        val h = Harness()
        h.settings.webPushEncrypted = true
        val session = armedAbc(h)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertTrue("fresh MESSAGE_WAKE inbound proofs even encrypted", unregistered(h.unifiedPush, "A"))
    }

    // ==================================================================
    // F2 hostile: legacy adopt-once collision stale callbacks
    // ==================================================================

    @Test
    fun f2_staleOldDistributor_distinctToken_ignored() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "B"; endpoint = "https://dist/B-ep" }
        h.settings.tokensByDistributor["A"] = "token-A"
        h.settings.tokensByDistributor["B"] = "token-B"
        val session = h.session()
        session.startOrUpdate()
        h.scheduler.runAll()

        session.onUnifiedPushUnregistered("token-A") // late old-distributor echo
        h.scheduler.runAll()
        assertEquals("stale UNREGISTERED keeps new endpoint", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
        assertTrue("stale UNREGISTERED keeps connected", session.state.connected)

        session.onUnifiedPushNewEndpoint("token-A", "https://dist/stale-old-a")
        h.scheduler.runAll()
        assertEquals("stale NEW_ENDPOINT keeps new endpoint", "https://dist/B-ep", h.settings.pushUnifiedEndpoint)
    }

    @Test
    fun f2_legacyAdoptOnceCollision_staleOldUnregistered_mustNotWipeNewEndpoint() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "B"; endpoint = "" }
        // pre-migration: old distributor A registered with the single legacy token L
        h.settings.legacyToken = "legacy-L"
        val session = h.session()
        session.startOrUpdate()
        h.scheduler.runAll()
        assertEquals("B adopted legacy (adopt-once)", "legacy-L", h.settings.getOrCreateToken("B"))
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/B-ep")
        h.scheduler.runAll()
        assertEquals("https://dist/B-ep", h.settings.pushUnifiedEndpoint)

        // hostile: old distributor A's stale UNREGISTERED echo carrying the legacy token
        session.onUnifiedPushUnregistered("legacy-L")
        h.scheduler.runAll()
        assertEquals(
            "stale legacy-token UNREGISTERED must not wipe the new endpoint",
            "https://dist/B-ep",
            h.settings.pushUnifiedEndpoint,
        )
        assertTrue("new endpoint stays connected", session.state.connected)
    }

    @Test
    fun f2_legacyAdoptOnceCollision_staleOldNewEndpoint_mustNotOverwrite() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "B"; endpoint = "" }
        h.settings.legacyToken = "legacy-L"
        val session = h.session()
        session.beginDistributorSwitch("A")
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/B-ep")
        h.scheduler.runAll()
        assertEquals("https://dist/B-ep", h.settings.pushUnifiedEndpoint)

        // hostile: stale NEW_ENDPOINT from old A carrying the same adopted legacy token
        session.onUnifiedPushNewEndpoint("legacy-L", "https://dist/stale-old-a")
        h.scheduler.runAll()
        assertEquals(
            "stale legacy-token NEW_ENDPOINT must not overwrite the new endpoint",
            "https://dist/B-ep",
            h.settings.pushUnifiedEndpoint,
        )
    }

    @Test
    fun f2_perDistributorEntries_surviveOtherDistributorRetire() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "A"; endpoint = "https://dist/A-ep" }
        h.settings.endpointsByDistributor["A"] = "https://dist/A-ep"
        val session = h.session()
        switchTo(h, session, "A", "B")
        endpointFor(h, session, "B", "https://dist/B-ep")
        // residual (a) reconcile: the retire-TRUE pin rides production-shaped
        // attribution (receiver threads the distributor's broadcast token);
        // unattributed wakes retain the old route on ambiguous evidence
        val tokenB = tokenFor(h.unifiedPush.registers, "B")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB)
        h.scheduler.runAll()
        assertTrue("A retired", unregistered(h.unifiedPush, "A"))
        assertEquals("A entry cleared on retire", "", h.settings.getPushUnifiedEndpoint("A"))
        assertEquals("B entry kept", "https://dist/B-ep", h.settings.getPushUnifiedEndpoint("B"))
    }

    // ==================================================================
    // F2 hostile: token re-minted between callback entry and queued publish
    // ==================================================================

    @Test
    fun f2_tokenRemintRace_queuedPublishDropped() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "B"; endpoint = "" }
        h.settings.tokensByDistributor["B"] = "token-B-1"
        val session = h.session()
        session.startOrUpdate()
        h.scheduler.runAll()

        session.onUnifiedPushNewEndpoint("token-B-1", "https://dist/B-ep") // queued publish pending
        // hostile: token superseded before the queued publish executes
        h.settings.removePushToken("B")
        h.settings.tokensByDistributor["B"] = "token-B-2"
        h.scheduler.runAll()
        assertFalse(
            "stale-token queued publish must be dropped",
            h.callbacks.endpointChanges.contains("https://dist/B-ep"),
        )
    }

    // ==================================================================
    // F3 hostile: leave-while-switching / stop-in-UP / rapid toggle
    // ==================================================================

    @Test
    fun f3_leaveWhileSwitching_pendingCleared_noResurrection() {
        val h = Harness()
        val session = armedAbc(h)
        assertTrue("pending armed", h.settings.savedSwitchPending.any { it?.target == "B" })

        // hostile: user leaves UnifiedPush mid-switch
        h.settings.mode = PushMode.DIRECT_NTFY
        session.startOrUpdate()
        h.scheduler.runAll()
        assertTrue("leave unregisters current B once", unregistered(h.unifiedPush, "B"))
        assertTrue("pending cleared on leave", h.settings.stored == null)

        // re-enter UnifiedPush: pending must not resurrect
        h.unifiedPush.discovered = "B"
        h.settings.mode = PushMode.UNIFIED_PUSH
        session.startOrUpdate()
        h.scheduler.runAll()
        endpointFor(h, session, "B", "https://dist/B-ep2")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertFalse("no resurrection retire of A after re-enter", unregistered(h.unifiedPush, "A"))
    }

    @Test
    fun f3_stopMidSwitch_noUnregister_noResurrection() {
        val h = Harness()
        val session = armedAbc(h)

        session.stop() // stop while staying in UP: must NOT unregister (regression guard)
        h.scheduler.runAll()
        assertTrue("stop() in UP must not unregister", h.unifiedPush.unregisters.isEmpty())
        assertTrue("pending cleared on stop", h.settings.stored == null)

        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertFalse("no retire after stop", unregistered(h.unifiedPush, "A"))

        session.startOrUpdate() // restart in UP re-registers, no unregister
        h.scheduler.runAll()
        assertTrue("restart registers B again", h.unifiedPush.registers.count { it.first == "B" } >= 1)
        assertTrue("no unregister on restart", h.unifiedPush.unregisters.isEmpty())
    }

    @Test
    fun f3_pushDisabledMidSwitch_cleared_noResurrection() {
        val h = Harness()
        val session = armedAbc(h)

        h.settings.enabled = false
        session.startOrUpdate()
        h.scheduler.runAll()
        assertTrue("disable unregisters current once", unregistered(h.unifiedPush, "B"))
        assertTrue("pending cleared on disable", h.settings.stored == null)

        h.settings.enabled = true
        h.unifiedPush.discovered = "B"
        session.startOrUpdate()
        h.scheduler.runAll()
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertFalse("no resurrection retire of A", unregistered(h.unifiedPush, "A"))
    }

    @Test
    fun f3_rapidToggle_upDirectUpDirect_unregistersOncePerLeaveCycle() {
        val h = Harness()
        h.settings.apply { enabled = true; mode = PushMode.UNIFIED_PUSH; distributor = "D"; endpoint = "https://dist/D-ep" }
        h.unifiedPush.discovered = "D"
        val session = h.session()
        session.startOrUpdate()
        h.scheduler.runAll()
        assertTrue(h.unifiedPush.unregisters.isEmpty())

        h.settings.mode = PushMode.DIRECT_NTFY
        session.startOrUpdate()
        h.scheduler.runAll()
        h.settings.mode = PushMode.UNIFIED_PUSH
        session.startOrUpdate()
        h.scheduler.runAll()
        h.settings.mode = PushMode.DIRECT_NTFY
        session.startOrUpdate()
        h.scheduler.runAll()
        h.settings.mode = PushMode.UNIFIED_PUSH
        session.startOrUpdate()
        h.scheduler.runAll()

        assertEquals("exactly one unregister per leave-cycle (2 leaves)", 2, h.unifiedPush.unregisters.size)
        assertTrue("every unregister targets D", h.unifiedPush.unregisters.all { it.first == "D" })
    }
}
