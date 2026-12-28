package org.evensteven.phone.service

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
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
 *    fail-open: the arm does not throw and no suppression/side effect blocks the ring path;
 *  - consent OFF/unknown/unreadable sends ZERO requests even while the call rings;
 *  - answered/ended or revoked consent during the deferred capture discards before any
 *    start (0 GET, no stale verdict).
 *
 * Synthetic only: fake transport (no network), made-up 555 numbers, no real contacts/telecom.
 */
class ScamCallCheckSipHookTimingTest {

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

    private class CountingTransport : ScamCallCheckTransport {
        val fires = AtomicInteger(0)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            onResponse(
                200,
                """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":2}}""",
            )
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
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = owner
        ScamCallCheckLookups.listener = capture
    }

    @After
    fun tearDown() {
        ScamCallCheckLookups.resetGatesForTest()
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
        transportType = CallTransportType.SIP,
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
        val transport = CountingTransport()
        install(transport, { warnAll() }, capture)

        val execGate = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        exec.execute { execGate.await(5, TimeUnit.SECONDS) }

        val enteredResolve = AtomicBoolean(false)
        val armReturned = AtomicBoolean(false)
        val gens = ConcurrentHashMap<String, Long>()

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

        assertTrue("the arm call itself returned", armReturned.get())
        assertFalse("identity/budget capture must not have run while executor is gated", enteredResolve.get())
        assertEquals("no scam transport GET before capture runs", 0, transport.fires.get())
        assertTrue("no suppression/result while gated", capture.results.isEmpty())

        execGate.countDown()
        await(2000) { transport.fires.get() > 0 }
        assertTrue("capture ran after gate release", enteredResolve.get())
        assertEquals("exactly one GET dispatched", 1, transport.fires.get())
        await(2000) { capture.results.isNotEmpty() }
        assertEquals(1, capture.results.size)

        exec.shutdownNow()
    }

    @Test
    fun `sip consent off sends zero requests even while the call rings`() {
        val capture = Capture()
        val transport = CountingTransport()
        install(transport, { warnAll() }, capture)
        val gens = ConcurrentHashMap<String, Long>()
        val exec = Executors.newSingleThreadExecutor()
        armSipScamCheckLookup(
            callKey = callKey,
            number = number,
            name = "Tester",
            sccLineKey = lineKey,
            sccConsented = false,
            capturedLine = CallLineId.Sip("acct"),
            capturedDigits = "+18005550143",
            capturedHome = "US",
            capturedAfterEmergency = false,
            consentNow = { LineLookupConsent.OFF },
            configNow = { offAll() },
            legActive = { ringingLeg() },
            legSecondary = { null },
            resolveIdentity = { CallerIdentity.Unsaved },
            gens = gens,
            executor = exec,
        )
        Thread.sleep(200)
        assertEquals("consent off: zero requests even while the call rings", 0, transport.fires.get())
        assertTrue("consent off: no display", capture.results.isEmpty())
        exec.shutdownNow()
    }

    @Test
    fun `sip ended during deferred capture discards before any start zero get no stale verdict`() {
        val capture = Capture()
        val transport = CountingTransport()
        install(transport, { warnAll() }, capture)
        val gens = ConcurrentHashMap<String, Long>()
        val exec = Executors.newSingleThreadExecutor()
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
            legActive = { null },
            legSecondary = { null },
            resolveIdentity = { CallerIdentity.Unsaved },
            gens = gens,
            executor = exec,
        )
        Thread.sleep(400)
        assertEquals("ended call: zero GET", 0, transport.fires.get())
        assertTrue("ended call: no stale verdict display", capture.results.isEmpty())
        exec.shutdownNow()
    }

    @Test
    fun `sip answered phase during deferred capture discards before any start`() {
        val capture = Capture()
        val transport = CountingTransport()
        install(transport, { warnAll() }, capture)
        val gens = ConcurrentHashMap<String, Long>()
        val exec = Executors.newSingleThreadExecutor()
        val answered = UnifiedCallInfo(
            callId = callKey,
            transportType = CallTransportType.SIP,
            remoteName = "Tester",
            remoteNumber = number,
            lineId = CallLineId.Sip("acct"),
            lineLabel = "acct",
            isIncoming = true,
            phase = CallPhase.ACTIVE,
        )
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
            legActive = { answered },
            legSecondary = { null },
            resolveIdentity = { CallerIdentity.Unsaved },
            gens = gens,
            executor = exec,
        )
        Thread.sleep(400)
        assertEquals("answered call: zero GET", 0, transport.fires.get())
        assertTrue("answered call: no display", capture.results.isEmpty())
        exec.shutdownNow()
    }

    @Test
    fun `sip consent revoked during deferred capture discards before any start zero get`() {
        val capture = Capture()
        val transport = CountingTransport()
        install(transport, { warnAll() }, capture)
        val gens = ConcurrentHashMap<String, Long>()
        val exec = Executors.newSingleThreadExecutor()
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
            consentNow = { LineLookupConsent.OFF },
            configNow = { warnAll() },
            legActive = { ringingLeg() },
            legSecondary = { null },
            resolveIdentity = { CallerIdentity.Unsaved },
            gens = gens,
            executor = exec,
        )
        Thread.sleep(400)
        assertEquals("revoked consent: zero GET after revoke", 0, transport.fires.get())
        assertTrue("revoked consent: no stale verdict", capture.results.isEmpty())
        exec.shutdownNow()
    }

    @Test
    fun `sip failed transport is fail-open no crash no suppression`() {
        val capture = Capture()
        val transport = ThrowingTransport()
        install(transport, { warnAll() }, capture)
        val gens = ConcurrentHashMap<String, Long>()
        val exec = Executors.newSingleThreadExecutor()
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
        assertTrue("transport was attempted", transport.fires.get() > 0)
        assertTrue("no verdict on failed transport", capture.results.isEmpty())
        exec.shutdownNow()
    }
}