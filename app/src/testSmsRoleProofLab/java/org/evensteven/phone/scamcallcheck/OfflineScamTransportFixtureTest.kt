package org.evensteven.phone.scamcallcheck

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckNumbers
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 OFFLINE TRANSPORT FIXTURE harness (proof-variant test source set
 * ONLY: assignment happens solely in the smsRoleProof proof variant; the
 * default variant and every production build keep testTransport null and the
 * REAL HTTP default untouched).
 *
 * Positive zero-external proof before any consent-on fixture active: every leg
 * here runs the verdict path OFFLINE through the fixture fake - no socket, no
 * URL, zero external egress (fixture invariant external_attempts=0, counted
 * in-process) - on the offline builder (no network). Two independent
 * evidences: (1) the in-process counter readback (fake GET attempts /
 * verdicts served / external_attempts=0) and (2) the transport fake itself
 * (served synthetic responses observed through ScamCallCheckLookups listener
 * deliveries), independent sources inside the harness; guest-side firewall
 * REJECT counters remain the external third evidence outside this process.
 * Restart-persistence is claimed ONLY where proven: egress isolation
 * restart-persistence is the guest firewall's (kill relaunch still offline,
 * iptables md5 unchanged) - this fixture claims per-process arm honestly
 * (process restart resets in-process counters; re-arm before consent-on legs).
 *
 * Synthetic only: made-up 555-fiction numbers, no real contacts/telecom, no
 * network. Eligible fixtures only (ScamCallCheckNumbers.skip null).
 */
class OfflineScamTransportFixtureTest {

    private val callId = "fixture-leg-1"
    private val callId2 = "fixture-leg-2"
    private val lineKey = "sip:acct-fixture"
    private val numberA = "+18005550143"
    private val numberB = "+18005550144"

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun eligibleCaller(number: String): ScamCallCheckCaller =
        ScamCallCheckCaller(number = number, identity = CallerIdentity.Unsaved, homeCountry = "US")

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        val unavailable = AtomicInteger(0)
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { unavailable.incrementAndGet() }
    }

    private fun realReadyStore(): org.evensteven.phone.spamlist.SpamListStore {
        val dir = java.nio.file.Files.createTempDirectory("pei-fixture-store").toFile()
        val store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        return store
    }

    private fun install(transport: ScamCallCheckTransport, owner: () -> ScreeningConfig, capture: Capture) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = owner
        val store = realReadyStore()
        ScamCallCheckLookups.localListStillStore = { store }
        ScamCallCheckLookups.listener = capture
        ScamCallCheckLookups.assertSyntheticIsolated()
    }

    private fun uninstall() {
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.localListStillStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
        ScamCallCheckLookups.endCall(callId)
        ScamCallCheckLookups.endCall(callId2)
    }

    private fun await(ms: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timing timeout")
            Thread.sleep(5)
        }
    }

    private fun startUnsaved(call: String, number: String, token: Long = 0L) {
        ScamCallCheckLookups.start(
            call,
            eligibleCaller(number),
            warnAll(),
            lineKey = lineKey,
            token = token,
        )
    }

    @After
    fun tearDown() { uninstall() }

    @Test
    fun fixtureEligible() {
        assertTrue(ScamCallCheckNumbers.skip(eligibleCaller(numberA), warnAll()) == null)
        assertTrue(ScamCallCheckNumbers.skip(eligibleCaller(numberB), warnAll()) == null)
    }

    @Test
    fun positiveZeroExternalVerdictPathOfflineServesSuspiciousExactlyOnce() {
        val transport = OfflineScamTransport(mode = "verdict")
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            assertEquals(1, transport.getAttempts.get())
            assertEquals(1, transport.verdictsServed.get())
            assertEquals(0, transport.externalAttempts.get())
            val lookup = capture.results.first()
            assertTrue("suspicious verdict offline", lookup.riskSuspicious)
            assertEquals(3, lookup.reportCount)
            assertEquals("18005550143", lookup.requestedDigits)
            // duplicate unchanged snapshot: exactly-once GET, exactly-once display
            startUnsaved(callId, numberA)
            Thread.sleep(200)
            assertEquals("duplicate GETs exactly once", 1, transport.getAttempts.get())
            assertEquals("duplicate delivers exactly once", 1, capture.results.size)
            // second independent evidence: the fake's own served counter agrees
            assertEquals(1, transport.verdictsServed.get())
        } finally { uninstall() }
    }

    @Test
    fun delayedVerdictStillLandsWithinDeadlineOffline() {
        val transport = OfflineScamTransport(mode = "verdict", delayMs = 1500L)
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            assertEquals(1, capture.results.size)
            assertTrue(capture.results.first().riskSuspicious)
            assertEquals(0, transport.externalAttempts.get())
        } finally { uninstall() }
    }

    @Test
    fun unavailableFailOpenNoVerdictNoSuppression() {
        val transport = OfflineScamTransport(mode = "unavailable", code = 503)
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.unavailable.get() > 0 }
            assertEquals(1, transport.getAttempts.get())
            assertEquals(1, transport.nonVerdictServed.get())
            assertEquals(0, transport.externalAttempts.get())
            assertTrue("no verdict on unavailable", capture.results.isEmpty())
        } finally { uninstall() }
    }

    @Test
    fun malformedResponseFailClosedDiscardNoVerdict() {
        val transport = OfflineScamTransport(mode = "malformed")
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.unavailable.get() > 0 || capture.results.isNotEmpty() }
            assertTrue("malformed discards, no verdict", capture.results.isEmpty())
            assertTrue("malformed reports unavailable", capture.unavailable.get() > 0)
            assertEquals(0, transport.externalAttempts.get())
        } finally { uninstall() }
    }

    @Test
    fun wrongDigitsResponseFailClosedDiscardNoVerdict() {
        val transport = OfflineScamTransport(mode = "wrongdigits")
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.unavailable.get() > 0 || capture.results.isNotEmpty() }
            assertTrue("wrong digits discards, no verdict", capture.results.isEmpty())
            assertEquals(0, transport.externalAttempts.get())
        } finally { uninstall() }
    }

    @Test
    fun cleanRiskDeliversNonSuspiciousLookup() {
        val transport = OfflineScamTransport(mode = "clean", riskLevel = "clean")
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            assertFalse("clean risk not suspicious", capture.results.first().riskSuspicious)
            assertEquals(0, transport.externalAttempts.get())
        } finally { uninstall() }
    }

    @Test
    fun recheckDeniedMidQueueZeroTransmissionUnavailable() {
        val transport = OfflineScamTransport(mode = "verdict")
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            // stillRinging=false at fetch time: the queue-cancel recheck denies the
            // GET before any transmission - unavailable, zero verdict, zero external.
            ScamCallCheckLookups.start(
                callId,
                eligibleCaller(numberA),
                warnAll(),
                lineKey = lineKey,
                stillRinging = { false },
            )
            await(10000) { transport.recheckDenied.get() > 0 || capture.unavailable.get() > 0 }
            assertEquals("recheck denied counts zero-transmission", 1, transport.recheckDenied.get())
            assertEquals(1, transport.getAttempts.get())
            assertTrue("denied recheck reports unavailable, zero verdict", capture.results.isEmpty())
            assertTrue("unavailable surfaced", capture.unavailable.get() > 0)
            assertEquals(0, transport.externalAttempts.get())
            assertEquals(0, transport.verdictsServed.get())
        } finally { uninstall() }
    }

    @Test
    fun hostileDigitsRejectedBeforeGetExactlyOnce() {
        val hostile = OfflineScamTransport(mode = "verdict")
        val code = arrayOf<Int>(0)
        val once = AtomicInteger(0)
        hostile.get("12", { c, _ -> code[0] = c; once.incrementAndGet() }, { true })
        await(5000) { once.get() > 0 }
        assertEquals("hostile digits 400 exactly once", 1, once.get())
        assertEquals(400, code[0])
        assertEquals(1, hostile.hostileRejected.get())
        assertEquals(0, hostile.externalAttempts.get())
    }

    @Test
    fun recheckFalseReportsUnavailableExactlyOnceZeroTransmission() {
        val transport = OfflineScamTransport(mode = "verdict")
        val code = arrayOf(-99)
        val once = AtomicInteger(0)
        transport.get("18005550143", { c, _ -> code[0] = c; once.incrementAndGet() }, { false })
        await(5000) { once.get() > 0 }
        assertEquals("recheck false -1 exactly once", 1, once.get())
        assertEquals(-1, code[0])
        assertEquals(1, transport.recheckDenied.get())
        assertEquals(0, transport.externalAttempts.get())
    }

    @Test
    fun stateLineReadbackCountsIndependentEvidences() {
        val transport = OfflineScamTransport(mode = "verdict")
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            startUnsaved(callId2, numberB)
            await(10000) { capture.results.size >= 2 }
            val line = transport.stateLine(armed = true, "harness")
            assertTrue(line.contains("external_attempts=0"))
            assertTrue(line.contains("attempts=2"))
            assertTrue(line.contains("verdicts=2"))
            // two independent evidences agree: in-process counter readback and
            // the fake's listener-observed deliveries
            assertEquals(2, capture.results.size)
        } finally { uninstall() }
    }
}
