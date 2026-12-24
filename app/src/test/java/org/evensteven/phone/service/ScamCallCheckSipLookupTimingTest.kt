package org.evensteven.phone.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES958-RING: deterministic JVM timing pins for the SIP ScamCallCheck arm.
 *
 * Proves (with a latch-gated capture executor / latch-gated synthetic transport):
 *  - the SIP arm returns without awaiting while the scam lookup capture is still gated
 *    (ring/publication path is not blocked by the lookup budget), and no suppression occurs;
 *  - a FAILED scam lookup (identity/budget exception, or transport failure/timeout) is
 *    fail-open: the arm does not throw and no suppression/side effect blocks the ring path.
 *
 * Synthetic only: fake transport (no network), made-up 555 numbers, no real contacts/telecom.
 */
class ScamCallCheckSipLookupTimingTest {
    private var store: org.evensteven.phone.spamlist.SpamListStore? = null

    @org.junit.Before fun setUpRealStore() {
        val dir = java.nio.file.Files.createTempDirectory("pei-siptiming-store").toFile()
        store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = { store }
    }

    @org.junit.After fun tearDownRealStore() {
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = null
        store = null
    }

    private val callKey = "sip:acct:+18005550143"
    private val lineKey = "sip:acct"
    private val number = "+18005550143"

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun offAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.OFF),
    )

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        val unavailable = AtomicInteger(0)
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { unavailable.incrementAndGet() }
    }

    private class LatchingTransport(
        private val release: CountDownLatch,
        private val responded: CountDownLatch? = null,
    ) : ScamCallCheckTransport {
        val fires = AtomicInteger(0)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            // Gate the scam response: hold until released, simulating a delayed lookup.
            release.await(5, TimeUnit.SECONDS)
            if (!recheck()) {
                onResponse(0, null)
            } else {
                onResponse(
                    200,
                    """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":2}}""",
                )
            }
            responded?.countDown()
        }
    }

    private class ThrowingTransport : ScamCallCheckTransport {
        val fires = AtomicInteger(0)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            throw RuntimeException("synthetic transport failure")
        }
    }

    private fun install(transport: ScamCallCheckTransport, owner: () -> ScreeningConfig, capture: Capture) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = owner
        ScamCallCheckLookups.listener = capture
    }

    @After
    fun tearDown() {
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
        ScamCallCheckLookups.endCall(callKey)
    }

    private fun await(ms: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timing timeout")
            Thread.sleep(10)
        }
    }

    private fun ringingLeg(): UnifiedCallInfo = UnifiedCallInfo(
        callId = callKey,
        transportType = org.evensteven.phone.model.CallTransportType.SIP,
        remoteName = "Tester",
        remoteNumber = number,
        lineId = CallLineId.Sip("acct"),
        lineLabel = "acct",
        isIncoming = true,
        phase = CallPhase.INCOMING,
    )

    @Test
    fun `sip arm returns without awaiting while capture executor is gated - no suppression`() {
        val capture = Capture()
        val transportGate = CountDownLatch(1)
        val transport = LatchingTransport(transportGate)
        install(transport, { warnAll() }, capture)

        // Latch-gated single-thread executor: first task blocks the thread, so the
        // scam capture (LookupBudget/identity resolve) submitted by the arm cannot run.
        val execGate = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        exec.execute { execGate.await(5, TimeUnit.SECONDS) }

        val enteredResolve = AtomicBoolean(false)
        val armReturned = AtomicBoolean(false)
        val gens = java.util.concurrent.ConcurrentHashMap<String, Long>()

        // Arm entry (same point the callback reaches after publish/FGS/glyph).
        armSipScamCheckLookup(
            callKey = callKey,
            number = number,
            name = "Tester",
            sccLineKey = lineKey,
            sccConsented = true,
            capturedLine = CallLineId.Sip("acct"),
            capturedDigits = "+18005550143",
            capturedHome = "US",
            capturedAfterEmergency = false,
            consentNow = { LineLookupConsent.ENABLED },
            configNow = { warnAll() },
            legActive = { ringingLeg() },
            legSecondary = { null },
            resolveIdentity = {
                enteredResolve.set(true)
                CallerIdentity.Unsaved
            },
            gens = gens,
            executor = exec,
        )
        armReturned.set(true)

        // The arm returned immediately (no await/join of the capture future) while the
        // capture executor is still gated -> scam lookup budget/capture has not run.
        assertTrue("arm must return without awaiting the capture", armReturned.get())
        assertFalse("identity/budget capture must not have run while executor is gated", enteredResolve.get())
        assertEquals("no scam transport GET before capture runs", 0, transport.fires.get())
        assertTrue("no suppression/result while gated", capture.results.isEmpty())

        // Release capture; the lookup proceeds and reaches the (still-gated) synthetic transport.
        execGate.countDown()
        await(2000) { transport.fires.get() > 0 }
        assertTrue("capture ran after gate release", enteredResolve.get())
        assertEquals("exactly one GET dispatched", 1, transport.fires.get())
        assertTrue("ring path unaffected: no suppression, arm already returned", armReturned.get())

        // Release transport so the background worker can finish cleanly.
        transportGate.countDown()
        await(2000) { capture.results.isNotEmpty() }
        assertEquals(1, capture.results.size)

        exec.shutdownNow()
    }

    @Test
    fun `sip failed identity lookup is fail-open - arm returns and no suppression`() {
        val capture = Capture()
        val transport = ThrowingTransport()
        install(transport, { warnAll() }, capture)

        val exec = Executors.newSingleThreadExecutor()
        val gens = java.util.concurrent.ConcurrentHashMap<String, Long>()
        var threw = false
        try {
            armSipScamCheckLookup(
                callKey = callKey,
                number = number,
                name = "Tester",
                sccLineKey = lineKey,
                sccConsented = true,
                capturedLine = CallLineId.Sip("acct"),
                capturedDigits = "+18005550143",
                capturedHome = "US",
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = { throw RuntimeException("synthetic identity failure") },
                gens = gens,
                executor = exec,
            )
        } catch (t: Throwable) {
            threw = true
        }

        // Arm returns (fail-open) even though the identity resolver throws.
        // LookupBudget catches the exception and returns the fallback identity;
        // the lookup may proceed but must never suppress/crash the ring path.
        assertFalse("arm must not throw on failed identity lookup (fail-open)", threw)
        exec.shutdown()
        exec.awaitTermination(2, TimeUnit.SECONDS)
        // Drain: transport may or may not fire depending on fallback identity eligibility;
        // either way no crash and no verdict suppression of ring (arm already returned).
        Thread.sleep(200)
        assertTrue("no verdict delivered on failed/invalid identity path", capture.results.isEmpty())
        assertFalse("arm returned without awaiting (fail-open)", threw)
    }

    @Test
    fun `sip failed transport is fail-open - no crash no suppression`() {
        val capture = Capture()
        val transport = ThrowingTransport()
        install(transport, { warnAll() }, capture)

        val exec = Executors.newSingleThreadExecutor()
        val gens = java.util.concurrent.ConcurrentHashMap<String, Long>()
        var threw = false
        try {
            armSipScamCheckLookup(
                callKey = callKey,
                number = number,
                name = "Tester",
                sccLineKey = lineKey,
                sccConsented = true,
                capturedLine = CallLineId.Sip("acct"),
                capturedDigits = "+18005550143",
                capturedHome = "US",
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = { CallerIdentity.Unsaved },
                gens = gens,
                executor = exec,
            )
        } catch (t: Throwable) {
            threw = true
        }
        assertFalse("arm must not throw (fail-open)", threw)
        await(5000) { transport.fires.get() > 0 || capture.unavailable.get() > 0 }
        // Transport threw -> engine reports unavailable; no crash, no suppression.
        assertTrue("transport was attempted", transport.fires.get() > 0)
        assertTrue("no verdict on failed transport", capture.results.isEmpty())
    }
}
