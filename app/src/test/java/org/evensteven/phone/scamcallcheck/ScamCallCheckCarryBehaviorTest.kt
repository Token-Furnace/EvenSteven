package org.evensteven.phone.scamcallcheck

import java.util.concurrent.CountDownLatch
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun rawBodyTop(digits: String): String =
    """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":3}}"""

/**
 * ES-PEI23 carry-behavior proofs through the real facade entry points. The mock
 * transport follows the production GET contract: the GET fires exactly once and
 * the raw response is always returned; every discard happens in the Handler
 * apply layer (facade carry revalidation plus the managers' apply), never by
 * cancelling the mock response. Eligible toll-free-class synthetic fixtures
 * only, eligibility asserted upfront so no case is vacuous. Listener
 * deliveries are queued results; apply-layer discard is pinned by facade carry
 * rejection before/after the state change, not by listener invocation counts.
 */
class ScamCallCheckCarryBehaviorTest {

    private val callId = "carry-behavior-1"
    private val lineKey = "sip:acct-carry"
    private val numberA = "+18005550143"
    private val numberB = "+18005550144"

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun eligibleCaller(number: String): ScamCallCheckCaller =
        ScamCallCheckCaller(number = number, identity = CallerIdentity.Unsaved, homeCountry = "US")

    private fun assertFixtureEligible(number: String) {
        assertNull(ScamCallCheckNumbers.skip(eligibleCaller(number), warnAll()))
    }

    private class RawOnce : ScamCallCheckTransport {
        val fires = AtomicInteger()
        val rawReturned = AtomicInteger()
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            rawReturned.incrementAndGet()
            onResponse(200, rawBodyTop(digits))
        }
    }

    private class RawHeld : ScamCallCheckTransport {
        val fires = AtomicInteger()
        val rawReturned = AtomicInteger()
        val release = CountDownLatch(1)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            Thread {
                release.await(5, TimeUnit.SECONDS)
                rawReturned.incrementAndGet()
                onResponse(200, rawBodyTop(digits))
            }.start()
        }
    }

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        val unavailable = mutableListOf<String>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { unavailable.add(callId) }
    }

    private fun install(transport: ScamCallCheckTransport, owner: () -> ScreeningConfig, capture: Capture) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = owner
        ScamCallCheckLookups.listener = capture
    }

    private fun uninstall() {
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
        ScamCallCheckLookups.endCall(callId)
    }

    private fun await(ms: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timing timeout")
            Thread.sleep(5)
        }
    }

    private fun startUnsaved(number: String, token: Long = 0L) {
        ScamCallCheckLookups.start(
            callId,
            eligibleCaller(number),
            warnAll(),
            lineKey = lineKey,
            token = token,
        )
    }

    private fun carryOf(lookup: ScamCallCheckLookup): org.evensteven.phone.model.ScamCallCheckCarry =
        org.evensteven.phone.model.ScamCallCheckCarry(
            lifetimeToken = lookup.lifetimeToken,
            generation = lookup.lookupGeneration,
            resolvedLineKey = lookup.resolvedLineKey,
            callerIdentity = lookup.callerIdentityClass,
            consentGeneration = lookup.consentGeneration,
            consentLine = lookup.consentLine,
        )

    @Test
    fun fixtureEligibilityUpfront() {
        assertFixtureEligible(numberA)
        assertFixtureEligible(numberB)
    }

    @Test
    fun normalExactlyOneGetOneQueuedDelivery() {
        assertFixtureEligible(numberA)
        val transport = RawOnce()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(numberA)
            await(10000) { capture.results.isNotEmpty() }
            assertEquals(1, transport.fires.get())
            assertEquals(1, transport.rawReturned.get())
            assertEquals(1, capture.results.size)
            startUnsaved(numberA)
            Thread.sleep(200)
            assertEquals("identical repeat must not GET again", 1, transport.fires.get())
            assertEquals("identical repeat must not queue again", 1, capture.results.size)
        } finally { uninstall() }
    }

    @Test
    fun duplicateWhilePendingExactlyOneGetOneQueuedDelivery() {
        assertFixtureEligible(numberA)
        val transport = RawHeld()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(numberA)
            await(10000) { transport.fires.get() >= 1 }
            startUnsaved(numberA)
            transport.release.countDown()
            await(10000) { capture.results.isNotEmpty() }
            assertEquals("duplicate while pending must GET exactly once", 1, transport.fires.get())
            assertEquals("duplicate while pending must queue exactly once", 1, capture.results.size)
        } finally { uninstall() }
    }

    @Test
    fun unsavedToSavedDuringFlightRawReturnedQueuedDiscard() {
        assertFixtureEligible(numberA)
        val transport = RawOnce()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(numberA)
            await(10000) { capture.results.isNotEmpty() }
            assertEquals(1, transport.rawReturned.get())
            val oldCarry = carryOf(capture.results.first())
            ScamCallCheckLookups.start(
                callId,
                ScamCallCheckCaller(number = numberA, identity = CallerIdentity.Saved("contact"), homeCountry = "US"),
                warnAll(),
                lineKey = lineKey,
            )
            assertFalse("protected refinement discards queued old carry at apply", ScamCallCheckLookups.verifyCarry(callId, oldCarry))
        } finally { uninstall() }
    }

    @Test
    fun revocationDuringFlightRawReturnedQueuedDiscard() {
        assertFixtureEligible(numberA)
        val transport = RawOnce()
        val capture = Capture()
        var live = warnAll()
        install(transport, { live }, capture)
        try {
            startUnsaved(numberA)
            await(10000) { capture.results.isNotEmpty() }
            assertEquals(1, transport.rawReturned.get())
            val oldCarry = carryOf(capture.results.first())
            live = ScreeningConfig(
                enabled = true,
                actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.OFF),
            )
            assertFalse("revocation discards queued old carry at apply", ScamCallCheckLookups.verifyCarry(callId, oldCarry))
        } finally { uninstall() }
    }

    @Test
    fun endSameIdReuseOldRawReturnedDiscardedNewCallUnaffected() {
        assertFixtureEligible(numberA)
        assertFixtureEligible(numberB)
        val transport = RawOnce()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(numberA)
            await(10000) { capture.results.isNotEmpty() }
            val oldLookup = capture.results.first()
            val oldCarry = carryOf(oldLookup)
            ScamCallCheckLookups.endCall(callId)
            capture.results.clear()
            startUnsaved(numberB, token = 7L)
            await(10000) { capture.results.isNotEmpty() }
            val newLookup = capture.results.first()
            val newCarry = carryOf(newLookup)
            assertEquals(2, transport.fires.get())
            assertEquals(2, transport.rawReturned.get())
            assertFalse("stale old carry must be rejected at apply", ScamCallCheckLookups.verifyCarry(callId, oldCarry))
            assertTrue("new call own carry must hold at apply", ScamCallCheckLookups.verifyCarry(callId, newCarry))
        } finally { uninstall() }
    }

    @Test
    fun bothRoutesFacadeEntryPointsQueuedDelivery() {
        assertFixtureEligible(numberA)
        assertFixtureEligible(numberB)
        val transport = RawOnce()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            ScamCallCheckLookups.start(
                "carry-sim-1",
                eligibleCaller(numberA),
                warnAll(),
                lineKey = "sim:1",
            )
            await(10000) { capture.results.size >= 1 }
            assertEquals(1, transport.fires.get())
            capture.results.clear()
            ScamCallCheckLookups.start(
                "carry-sip-1",
                ScamCallCheckCaller(number = numberB, identity = CallerIdentity.Unsaved, homeCountry = "US", sipAddress = "acct-carry"),
                warnAll(),
                lineKey = "sip:acct-carry-2",
            )
            await(10000) { capture.results.size >= 1 }
            assertEquals(2, transport.fires.get())
        } finally {
            ScamCallCheckLookups.endCall("carry-sim-1")
            ScamCallCheckLookups.endCall("carry-sip-1")
            uninstall()
        }
    }
}
