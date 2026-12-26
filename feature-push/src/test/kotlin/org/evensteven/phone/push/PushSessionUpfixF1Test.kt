package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/**
 * F1 (distributor switch ordering) RED-on-base tests, driven through the PushSession
 * public surface that EXISTS on base 9ec089d5.
 *
 * They replicate the settings UI onSave order for a UnifiedPush distributor switch
 * A -> B (LinesAndSettingsSheet.kt:718-737): unregisterUnifiedPushIfNeeded(prevDist)
 * (:721) before the saves (:723-731) and startOrUpdate() (:734) which registers the
 * NEW distributor (PushSession.kt:110). Base unregisters OLD first; the wanted order
 * (register-new -> endpoint -> proof -> retire-old) is asserted, so every test below
 * FAILS RED on base in the direction of the fault.
 *
 * After the fix these same flows must produce register(B) first (see
 * PushSessionUpfixF1NewApiTest.kt for the beginDistributorSwitch acceptance tests).
 */
class PushSessionUpfixF1Test {

    private class OrderedFakeUnifiedPush(private val inner: FakeUnifiedPush) : PushUnifiedPushOps {
        /** Merged call order of register/unregister, "register:<pkg>" / "unregister:<pkg>". */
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

    private fun newSession(initialDistributor: String = "A", initialEndpoint: String = "https://dist/A-endpoint"): PushSession {
        settings = FakeSettings().apply {
            enabled = true
            mode = PushMode.UNIFIED_PUSH
            distributor = initialDistributor
            endpoint = initialEndpoint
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

    /** UI onSave replica: unregister-old-first call (:721) -> save B (:725) -> startOrUpdate (:734). */
    private fun uiSwitchAtoB(session: PushSession, prevDist: String) {
        session.unregisterUnifiedPushIfNeeded(prevDist)
        settings.setPushDistributorPackage("B")
        session.startOrUpdate()
    }

    private fun regIndexOf(pkg: String): Int = unifiedPush.events.indexOfFirst { it == "register:$pkg" }
    private fun unregIndexOf(pkg: String): Int = unifiedPush.events.indexOfFirst { it == "unregister:$pkg" }
    private fun unregistered(pkg: String): Boolean = innerUp.unregisters.any { it.first == pkg }

    // -- F1-order: wanted register(B) BEFORE unregister(A) -------------------

    @Test
    @Ignore("superseded by PushSessionUpfixF1NewApiTest acceptance: retire requires endpoint+proof, plain replica without them never sends unregister")
    fun uiReplicaSwitchAtoB_registersNewBeforeUnregisteringOld() {
        val session = newSession()
        val prevDist = settings.pushDistributorPackage

        uiSwitchAtoB(session, prevDist)
        scheduler.runAll()

        assertTrue("register(B) must be sent", innerUp.registers.any { it.first == "B" })
        val registerB = regIndexOf("B")
        val unregisterA = unregIndexOf("A")
        assertTrue(
            "WANTED order: register(B) before unregister(A); base unregisters old first",
            registerB != -1 && unregisterA != -1 && registerB < unregisterA,
        )
    }

    @Test
    fun uiReplicaSwitchAtoB_fullChain_retireOnlyAfterEndpointAndProof() {
        val session = newSession()
        val prevDist = settings.pushDistributorPackage

        uiSwitchAtoB(session, prevDist)
        scheduler.runAll()

        // No retire may happen before the new endpoint arrived and the proof wake dispatched.
        assertFalse(
            "no retire before endpoint/proof (base unregisters old first)",
            unregistered("A"),
        )

        val tokenB = innerUp.registers.firstOrNull { it.first == "B" }?.second ?: "device-token"
        session.onUnifiedPushNewEndpoint(tokenB, "https://dist/B-endpoint")
        scheduler.runAll()
        assertEquals("https://dist/B-endpoint", settings.endpoint)

        // endpoint alone must not retire the old distributor yet (proof missing)
        assertFalse(
            "no retire before proof wake (base unregisters old first)",
            unregistered("A"),
        )

        // proof: fresh inbound message through distributor B (PR #906 R-A);
        // production-shaped attribution (residual (a): unattributed wakes retain
        // the old route on ambiguous evidence)
        session.handleUnifiedPushMessage(PushSession.MESSAGE_WAKE, tokenB)
        scheduler.runAll()
        assertTrue("proof wake dispatched", callbacks.serviceStarts >= 1)

        assertTrue("old distributor retired only now", unregistered("A"))
        val registerB = regIndexOf("B")
        val unregisterA = unregIndexOf("A")
        assertTrue(
            "WANTED order: register(B) before unregister(A)",
            registerB != -1 && unregisterA != -1 && registerB < unregisterA,
        )
    }

    // -- F1b: RegistrationFailed(new) -> old NEVER unregistered --------------

    @Test
    fun uiReplicaSwitchAtoB_registrationFailedNew_oldNeverUnregistered() {
        val session = newSession()
        val prevDist = settings.pushDistributorPackage

        uiSwitchAtoB(session, prevDist)
        scheduler.runAll()

        val tokenB = innerUp.registers.firstOrNull { it.first == "B" }?.second ?: "device-token"
        session.onUnifiedPushRegistrationFailed(tokenB)
        scheduler.runAll()

        assertFalse(
            "RegistrationFailed(new) must abort the switch; old distributor NEVER unregistered (base unregisters old first)",
            unregistered("A"),
        )
        // old route intact: A's endpoint untouched
        assertEquals("https://dist/A-endpoint", settings.endpoint)
    }

    // -- F1c: no endpoint / no proof -> retire never sent --------------------

    @Test
    fun uiReplicaSwitchAtoB_withoutEndpointAndProof_retireNeverSent() {
        val session = newSession()
        val prevDist = settings.pushDistributorPackage

        uiSwitchAtoB(session, prevDist)
        scheduler.runAll()
        scheduler.fireDelayed()

        assertFalse(
            "without endpoint and proof the old distributor must stay registered (base unregisters old first)",
            unregistered("A"),
        )
        assertTrue("register(B) sent", innerUp.registers.any { it.first == "B" })
    }
}
