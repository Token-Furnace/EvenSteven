package org.evensteven.phone.push

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Repair regression tests (PR #906 reviewer R-A..R-D) RED on 0e2541e2.
 * Proof of a distributor switch = FRESH inbound message/wake through the
 * CURRENT target distributor, bound to the armed epoch; local timers, generic
 * wakes and stale queued callbacks must never retire.
 */
class PushSessionUpfixRepairTest {

    private class PersistentFakeSettings : PushSettingsProvider {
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
        var stored: PushSettingsProvider.SwitchPendingState? = null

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
        override fun loadSwitchPending(): PushSettingsProvider.SwitchPendingState? = stored
        override fun saveSwitchPending(state: PushSettingsProvider.SwitchPendingState?) {
            stored = state
        }
    }

    private class Harness {
        val settings = PersistentFakeSettings().apply {
            enabled = true
            mode = PushMode.UNIFIED_PUSH
            distributor = "A"
            endpoint = "https://dist/A-endpoint"
        }
        val callbacks = FakeCallbacks()
        val unifiedPush = FakeUnifiedPush()
        val factory = FakeClientFactory()
        val scheduler = QueuedScheduler()
        val wakeLock = RecordingWakeLock()
        val clock = FixedClock()
        val elapsed = FixedClock()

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
                webPushKeys = FakeKeys(),
                elapsed = elapsed,
            )
        }
    }

    private fun tokenFor(registers: List<Pair<String, String>>, pkg: String): String =
        registers.firstOrNull { it.first == pkg }?.second ?: "device-token"

    // -- R-A: dropped messages + drained scheduler must preserve A -----------

    @Test
    fun ra_droppedMessagesDrain_keepsA_untilFreshInboundThroughB() {
        val h = Harness()
        val session = h.session()
        session.beginDistributorSwitch("A")
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        assertTrue("register(B) sent", h.unifiedPush.registers.any { it.first == "B" })

        val tokenB = tokenFor(h.unifiedPush.registers, "B")
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/ep-b")
        h.scheduler.runAll()
        h.scheduler.fireDelayed() // drain any proof timer with all messages dropped
        assertFalse("dropped messages + drained scheduler: A must survive", h.unifiedPush.unregisters.any { it.first == "A" })

        // generic local wake (direct-ntfy/provider/TEST style) must NOT prove the switch
        session.handleIncomingPushWake()
        h.scheduler.runAll()
        assertFalse("generic wake must not retire A", h.unifiedPush.unregisters.any { it.first == "A" })

        // fresh inbound message through current distributor B completes the switch
        // (production-shaped attribution: the receiver threads the distributor's
        // broadcast token; residual (a) keeps the old route on unattributed wakes)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB)
        h.scheduler.runAll()
        assertTrue("fresh inbound through B retires A", h.unifiedPush.unregisters.any { it.first == "A" })
    }

    // -- R-B: rapid A->B->C, B's stale proof must not retire before C proves --

    @Test
    fun rb_rapidAbc_bStaleProofDoesNotRetire_beforeCProof() {
        val h = Harness()
        val session = h.session()
        session.beginDistributorSwitch("A")
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        val tokenB = tokenFor(h.unifiedPush.registers, "B")
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/ep-b")
        h.scheduler.runAll()

        // user rapidly selects C while B's proof window is open
        session.beginDistributorSwitch("B")
        h.settings.setPushDistributorPackage("C")
        session.startOrUpdate()
        h.scheduler.runAll()
        h.scheduler.fireDelayed()
        assertFalse("B stale proof must not retire A before C proves", h.unifiedPush.unregisters.any { it.first == "A" })
        assertFalse("B stale proof must not retire B itself before C proves", h.unifiedPush.unregisters.any { it.first == "B" })

        // C endpoint + fresh inbound through C retires A and B
        val tokenC = tokenFor(h.unifiedPush.registers, "C")
        session.onUnifiedPushNewEndpoint(tokenC, "https://dist/ep-c")
        h.scheduler.runAll()
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertTrue("after C proof A retired", h.unifiedPush.unregisters.any { it.first == "A" })
        assertTrue("after C proof B retired", h.unifiedPush.unregisters.any { it.first == "B" })
    }

    // -- R-Bb: stale epoch message while current B again must not retire ------

    @Test
    fun rbb_staleEpochMessageWhileCurrentB_noRetire() {
        val h = Harness()
        val session = h.session()
        session.beginDistributorSwitch("A")
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        val tokenB = tokenFor(h.unifiedPush.registers, "B")
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/ep-b")
        h.scheduler.runAll()

        // user selects C: new epoch invalidates B's armed proof
        session.beginDistributorSwitch("B")
        h.settings.setPushDistributorPackage("C")
        session.startOrUpdate()
        h.scheduler.runAll()

        // stale B-epoch inbound message while current distributor is B again
        h.settings.setPushDistributorPackage("B")
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertFalse("stale epoch message must not retire A", h.unifiedPush.unregisters.any { it.first == "A" })
        assertFalse("stale epoch message must not retire B", h.unifiedPush.unregisters.any { it.first == "B" })
    }

    // -- R-C: queued B endpoint runnable after C selected must not arm/retire --

    @Test
    fun rc_queuedBEndpointAfterCSelected_noWrongArm() {
        val h = Harness()
        val session = h.session()
        session.beginDistributorSwitch("A")
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        val tokenB = tokenFor(h.unifiedPush.registers, "B")
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/ep-b") // queued publish captured at B time
        // switch to C before the queued runnables execute
        session.beginDistributorSwitch("B")
        h.settings.setPushDistributorPackage("C")
        session.startOrUpdate()
        h.scheduler.runAll()
        h.scheduler.fireDelayed()
        session.handleIncomingPushWake() // generic wake must not retire for the stale B arm
        h.scheduler.runAll()
        assertFalse("stale B arm must not retire A", h.unifiedPush.unregisters.any { it.first == "A" })
        assertFalse("stale B arm must not retire B", h.unifiedPush.unregisters.any { it.first == "B" })
    }

    // -- R-D: persisted pending switch survives PushSession recreation ---------

    @Test
    fun rd_persistedPendingSurvivesRecreation_cProofRetiresA() {
        val h = Harness()
        val session = h.session()
        session.beginDistributorSwitch("A")
        h.settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        h.scheduler.runAll()
        val tokenB = tokenFor(h.unifiedPush.registers, "B")
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/ep-b")
        h.scheduler.runAll()

        // process death: recreate the session over the same settings store
        val session2 = h.session()
        session2.beginDistributorSwitch("B") // UI re-saves under C after restart
        h.settings.setPushDistributorPackage("C")
        session2.startOrUpdate()
        h.scheduler.runAll()
        val tokenC = tokenFor(h.unifiedPush.registers, "C")
        session2.onUnifiedPushNewEndpoint(tokenC, "https://dist/ep-c")
        h.scheduler.runAll()
        session2.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE)
        h.scheduler.runAll()
        assertTrue("recreated session completes switch: A retired after C proof", h.unifiedPush.unregisters.any { it.first == "A" })
    }
}
