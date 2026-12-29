package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F1 acceptance tests for the FIX API: PushSession.beginDistributorSwitch(prevDistributor).
 *
 * COMPILES ONLY AFTER THE FIX — on base 9ec089d5 `beginDistributorSwitch` does not exist
 * (PushSession.kt has only unregisterUnifiedPushIfNeeded :184), so this file is a compile
 * error there (RED). It becomes the behavioural acceptance suite once the impl seat adds
 * beginDistributorSwitch per DESIGN.md F1.
 *
 * Wanted contract pinned here (DESIGN.md F1 fix):
 *  - beginDistributorSwitch(prev) records the pending retire; it NEVER unregisters up front.
 *  - Retire of prev happens ONLY after: register(new) sent, endpoint received for the new
 *    distributor's token, proof dispatched (fresh inbound connector message through the
 *    current target distributor, PR #906 R-A), then unregister(prev) + clear prev entry.
 *  - RegistrationFailed(new token) -> switch aborted, old NEVER unregistered.
 *  - No endpoint / no proof -> retire never sent.
 *  - beginDistributorSwitch("") clears any pending retire.
 */
class PushSessionUpfixF1NewApiTest {

    private class OrderedFakeUnifiedPush(private val inner: FakeUnifiedPush) : PushUnifiedPushOps {
        val events = mutableListOf<String>()

        override fun discoverDistributorPackage(): String = inner.discoverDistributorPackage()

        override fun register(distributorPackage: String, token: String) {
            inner.register(distributorPackage, token)
            events += "register:$distributorPackage"
        }

        override fun unregister(distributorPackage: String, token: String) {
            inner.unregister(distributorPackage, token)
            events += "unregister:$distributorPackage"
        }
    }

    private lateinit var settings: FakeSettings
    private lateinit var callbacks: FakeCallbacks
    private lateinit var innerUp: FakeUnifiedPush
    private lateinit var unifiedPush: OrderedFakeUnifiedPush
    private lateinit var factory: FakeClientFactory
    private lateinit var scheduler: QueuedScheduler
    private lateinit var wakeLock: RecordingWakeLock
    private lateinit var clock: FixedClock
    private lateinit var elapsed: FixedClock

    private fun newSession(): PushSession {
        settings = FakeSettings().apply {
            enabled = true
            mode = PushMode.UNIFIED_PUSH
            distributor = "A"
            endpoint = "https://dist/A-endpoint"
        }
        callbacks = FakeCallbacks()
        innerUp = FakeUnifiedPush()
        unifiedPush = OrderedFakeUnifiedPush(innerUp)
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
        )
    }

    /** UI switch A -> B staying UnifiedPush: begin switch, save B, startOrUpdate. */
    private fun switchAtoB(session: PushSession) {
        session.beginDistributorSwitch("A")
        settings.setPushDistributorPackage("B")
        session.startOrUpdate()
    }

    private fun regIndexOf(pkg: String): Int = unifiedPush.events.indexOfFirst { it == "register:$pkg" }
    private fun unregIndexOf(pkg: String): Int = unifiedPush.events.indexOfFirst { it == "unregister:$pkg" }
    private fun unregistered(pkg: String): Boolean = innerUp.unregisters.any { it.first == pkg }

    // -- F1-order ------------------------------------------------------------

    @Test
    fun beginSwitchAtoB_registersNewBeforeUnregisteringOld() {
        val session = newSession()

        switchAtoB(session)
        scheduler.runAll()

        assertTrue("register(B) sent", innerUp.registers.any { it.first == "B" })
        // beginDistributorSwitch must not unregister up front
        assertFalse("no unregister before the new registration settles", unregistered("A"))
    }

    @Test
    fun beginSwitchAtoB_fullChain_retireOnlyAfterEndpointAndProof() {
        val session = newSession()

        switchAtoB(session)
        scheduler.runAll()
        assertFalse("no retire before endpoint", unregistered("A"))

        val tokenB = innerUp.registers.firstOrNull { it.first == "B" }?.second ?: "device-token"
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/B-endpoint")
        scheduler.runAll()
        assertEquals("https://dist/B-endpoint", settings.endpoint)
        assertFalse("endpoint alone must not retire old yet (proof missing)", unregistered("A"))

        // proof: fresh inbound message through distributor B (PR #906 R-A: a
        // generic local wake never completes the switch proof); production-shaped
        // attribution (residual (a): unattributed wakes retain the old route)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB)
        scheduler.runAll()
        assertTrue("proof wake dispatched", callbacks.serviceStarts >= 1)

        assertTrue("old retired only after endpoint + proof", unregistered("A"))
        val registerB = regIndexOf("B")
        val unregisterA = unregIndexOf("A")
        assertTrue(
            "WANTED order: register(B) before unregister(A)",
            registerB != -1 && unregisterA != -1 && registerB < unregisterA,
        )
    }

    // -- F1b -----------------------------------------------------------------

    @Test
    fun beginSwitchAtoB_registrationFailedNew_oldNeverUnregistered() {
        val session = newSession()

        switchAtoB(session)
        scheduler.runAll()

        val tokenB = innerUp.registers.firstOrNull { it.first == "B" }?.second ?: "device-token"
        session.onUnifiedPushRegistrationFailed(tokenB)
        scheduler.runAll()

        assertFalse(
            "RegistrationFailed(new) aborts the switch: old NEVER unregistered",
            unregistered("A"),
        )
        assertEquals("old route intact (A endpoint kept)", "https://dist/A-endpoint", settings.endpoint)
    }

    // -- F1c -----------------------------------------------------------------

    @Test
    fun beginSwitchAtoB_withoutEndpointAndProof_retireNeverSent() {
        val session = newSession()

        switchAtoB(session)
        scheduler.runAll()
        scheduler.fireDelayed()

        assertFalse("no endpoint and no proof: retire never sent", unregistered("A"))
        assertTrue("register(B) sent", innerUp.registers.any { it.first == "B" })
        assertEquals("old stays registered (A endpoint kept)", "https://dist/A-endpoint", settings.endpoint)
    }

    // -- beginDistributorSwitch("") clears pending ---------------------------

    @Test
    fun beginSwitchBlankPrev_clearsPendingRetire() {
        val session = newSession()

        session.beginDistributorSwitch("A")
        session.beginDistributorSwitch("") // blank prev clears the pending retire
        settings.setPushDistributorPackage("B")
        session.startOrUpdate()
        scheduler.runAll()

        val tokenB = innerUp.registers.firstOrNull { it.first == "B" }?.second ?: "device-token"
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/B-endpoint")
        scheduler.runAll()
        session.handleIncomingPushWake()
        scheduler.runAll()

        assertFalse("pending cleared: old distributor never retired", unregistered("A"))
    }
}
