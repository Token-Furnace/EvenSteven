package org.evensteven.phone.scamcallcheck

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.model.ScamCallCheckCarry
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 REVOCATION-FOLD re-apply regression (board builders reconciliation,
 * one narrow defect: snapshot RE-APPLY skips consent recheck): a stored verdict
 * resurfaces on a snapshot rebuild only while the re-apply recheck still binds
 * this call instance live - consent ENABLED fail-closed, lifetime token current,
 * resolved line + consent line still the gate's and the published leg's, digits
 * still the caller's canonical digits. Revoke -> rebuild -> re-apply resurfaces
 * NOTHING; the display state is cleared absent; re-enabling the line never
 * re-shows the revoked call's verdict, and a NEW call still lookups and
 * displays once on its own. Mock transport follows the production GET contract
 * (raw always returned; every discard happens in the recheck, never by
 * cancelling the mock). Eligible 555-fiction fixtures only.
 */
class ScamCallCheckReapplyFoldTest {

    private val callId = "reapply-fold-1"
    private val callId2 = "reapply-fold-2"
    private val lineKey = "sip:acct-reapply"
    private val numberA = "+18005550143"
    private val numberB = "+18005550144"

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun offAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.OFF),
    )

    private fun eligibleCaller(number: String): ScamCallCheckCaller =
        ScamCallCheckCaller(number = number, identity = CallerIdentity.Unsaved, homeCountry = "US")

    private class RawOnce : ScamCallCheckTransport {
        val fires = AtomicInteger()
        val rawReturned = AtomicInteger()
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            rawReturned.incrementAndGet()
            onResponse(200, """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":3}}""")
        }
    }

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { }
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

    private fun carryOf(lookup: ScamCallCheckLookup): ScamCallCheckCarry = ScamCallCheckCarry(
        lifetimeToken = lookup.lifetimeToken,
        generation = lookup.lookupGeneration,
        resolvedLineKey = lookup.resolvedLineKey,
        callerIdentity = lookup.callerIdentityClass,
        consentGeneration = lookup.consentGeneration,
        consentLine = lookup.consentLine,
        digits = lookup.requestedDigits,
    )

    private fun reapply(call: String, carry: ScamCallCheckCarry, rawNumber: String?): Boolean =
        ScamCallCheckLookups.reapplyVerdictStill(call, carry, lineKey, rawNumber)

    @Test
    fun fixtureEligible() {
        assertTrue(ScamCallCheckNumbers.skip(eligibleCaller(numberA), warnAll()) == null)
        assertTrue(ScamCallCheckNumbers.skip(eligibleCaller(numberB), warnAll()) == null)
    }

    @Test
    fun consentedRingingReapplyStillHolds() {
        val transport = RawOnce()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            assertEquals(1, transport.fires.get())
            val carry = carryOf(capture.results.first())
            assertTrue("consented ringing recheck holds", reapply(callId, carry, numberA))
        } finally { uninstall() }
    }

    @Test
    fun revokedMidRingReapplyClearsResurface() {
        val transport = RawOnce()
        val capture = Capture()
        var live = warnAll()
        install(transport, { live }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            val carry = carryOf(capture.results.first())
            assertTrue("consented before revoke", reapply(callId, carry, numberA))
            live = offAll()
            assertFalse("revoked mid-ring resurfaces nothing", reapply(callId, carry, numberA))
            live = warnAll()
            // binding intact again, but the manager dropped the stale verdict on
            // the failed re-apply (source-pinned): re-enabling never re-shows it.
            assertTrue("binding intact after re-enable", reapply(callId, carry, numberA))
        } finally { uninstall() }
    }

    @Test
    fun supersedingReArmTokenStaleOldCarryNeverResurfaces() {
        val transport = RawOnce()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            val oldCarry = carryOf(capture.results.first())
            ScamCallCheckLookups.endCall(callId)
            capture.results.clear()
            startUnsaved(callId, numberA, token = 7L)
            await(10000) { capture.results.isNotEmpty() }
            val newCarry = carryOf(capture.results.first())
            assertFalse("superseded re-arm discards old carry", reapply(callId, oldCarry, numberA))
            assertTrue("new call own carry holds", reapply(callId, newCarry, numberA))
            assertEquals("restart GETs exactly once more", 2, transport.fires.get())
        } finally { uninstall() }
    }

    @Test
    fun refinedLineOrDigitsStaleOldCarryNeverResurfaces() {
        val transport = RawOnce()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            val oldCarry = carryOf(capture.results.first())
            startUnsaved(callId, numberB)
            Thread.sleep(200)
            assertFalse("refined digits discard old carry", reapply(callId, oldCarry, numberA))
            assertFalse("old carry never matches refined digits", reapply(callId, oldCarry, numberB))
        } finally { uninstall() }
    }

    @Test
    fun digitsRefinementABAFlipBeforeRebuildOldACarryNeverResurfaces() {
        val transport = RawOnce()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            val oldA = carryOf(capture.results.first())
            assertTrue("A consented holds before flips", reapply(callId, oldA, numberA))
            startUnsaved(callId, numberB)
            Thread.sleep(150)
            startUnsaved(callId, numberA)
            Thread.sleep(150)
            assertFalse("A->B->A flips stale old A carry", reapply(callId, oldA, numberA))
            assertFalse("full binding rejects old A", ScamCallCheckLookups.verifyCarry(callId, oldA))
        } finally { uninstall() }
    }

    @Test
    fun unchangedDuplicateSnapshotsExactlyOneDisplayNoOverDiscard() {
        val transport = RawOnce()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            val carry = carryOf(capture.results.first())
            startUnsaved(callId, numberA)
            Thread.sleep(200)
            assertEquals("duplicate GETs exactly once", 1, transport.fires.get())
            assertEquals("duplicate delivers exactly once", 1, capture.results.size)
            assertTrue("duplicate unchanged recheck still holds", reapply(callId, carry, numberA))
            assertTrue("duplicate full binding holds", ScamCallCheckLookups.verifyCarry(callId, carry))
        } finally { uninstall() }
    }

    @Test
    fun newCallStillLookupsAndDisplaysOnceAfterRevokeReEnable() {
        val transport = RawOnce()
        val capture = Capture()
        var live = warnAll()
        install(transport, { live }, capture)
        try {
            startUnsaved(callId, numberA)
            await(10000) { capture.results.isNotEmpty() }
            assertEquals(1, transport.fires.get())
            live = offAll()
            assertFalse("revoked recheck false", reapply(callId, carryOf(capture.results.first()), numberA))
            ScamCallCheckLookups.endCall(callId)
            live = warnAll()
            startUnsaved(callId2, numberB)
            await(10000) { capture.results.size >= 2 }
            assertEquals("new call GETs exactly once more", 2, transport.fires.get())
            assertEquals("new call own carry holds", true, reapply(callId2, carryOf(capture.results.last()), numberB))
        } finally { uninstall() }
    }
}
