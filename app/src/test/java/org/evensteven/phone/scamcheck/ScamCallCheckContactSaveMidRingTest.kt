package org.evensteven.phone.scamcheck

import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * ES-PEI23 reopen repair: a newly-saved PROTECTED CONTACT during ringing
 * (SIM and SIP line identities) must suppress the verdict through the real
 * lookup manager behavior - the queued lookup is cancelled with zero
 * transmission and zero display, a fresh saved contact never starts one, and
 * an already-displayed verdict never resurfaces after the contact save. Not
 * source strings: every assertion runs the real ScamCallCheckLookups.start /
 * reapply paths with a transport that honours the production recheck contract
 * (counts only what would leave as a GET). Made-up 555 fixtures only.
 */
class ScamCallCheckContactSaveMidRingTest {

    private class Gated : ScamCallCheckTransport {
        val gets = AtomicInteger()
        val cancelled = AtomicInteger()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val failures = AtomicReference<Throwable?>(null)
        private val ex = Executors.newSingleThreadExecutor { Thread(it, "cs-gated").apply { isDaemon = true } }
        private val tasksStarted = AtomicInteger()
        private val tasksFinished = AtomicInteger()
        val allTasksDone = CountDownLatch(1)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            tasksStarted.incrementAndGet()
            ex.execute {
                try {
                    started.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                    if (!recheck()) { cancelled.incrementAndGet(); onResponse(-1, null); return@execute }
                    gets.incrementAndGet()
                    onResponse(200, """{"phoneNumber":{"digits":"18005550143","e164":"+18005550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
                } catch (t: Throwable) {
                    failures.set(t)
                    throw t
                } finally {
                    if (tasksFinished.incrementAndGet() == tasksStarted.get()) allTasksDone.countDown()
                }
            }
        }
    }

    private class Once : ScamCallCheckTransport {
        val gets = AtomicInteger()
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            gets.incrementAndGet()
            onResponse(200, """{"phoneNumber":{"digits":"18005550143","e164":"+18005550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
        }
    }

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        val unavailable = mutableListOf<String>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { unavailable.add(callId) }
    }

    private fun unsaved(): ScamCallCheckCaller = ScamCallCheckCaller(
        number = "+18005550143", presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Unsaved, homeCountry = "US",
    )

    private fun saved(): ScamCallCheckCaller = ScamCallCheckCaller(
        number = "+18005550143", presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Saved("Friend"), homeCountry = "US",
    )

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun settle(t: Gated) {
        if (!t.allTasksDone.await(5, TimeUnit.SECONDS)) throw AssertionError("harness completion timeout")
        val failure = t.failures.get()
        if (failure != null) throw failure
    }

    private fun awaitResults(capture: Capture, ms: Long = 10000) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (capture.results.isEmpty()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timing timeout")
            Thread.sleep(5)
        }
    }

    @Test fun simContactSavedMidRingCancelsQueuedZeroTransmissionZeroDisplay() {
        val transport = Gated()
        val capture = Capture()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = capture
        try {
            ScamCallCheckLookups.start("cs-sim-1", unsaved(), warnAll(), lineKey = "sim:1")
            transport.started.await(5, TimeUnit.SECONDS)
            // The contact was saved mid-ring: the caller is protected now.
            ScamCallCheckLookups.start("cs-sim-1", saved(), warnAll(), lineKey = "sim:1")
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertTrue(capture.results.isEmpty())
            assertTrue(capture.unavailable.isEmpty())
            assertTrue(ScamCallCheckLookups.startedIdentities("cs-sim-1").isEmpty())
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.endCall("cs-sim-1")
        }
    }

    @Test fun sipContactSavedMidRingCancelsQueuedZeroTransmissionZeroDisplay() {
        val transport = Gated()
        val capture = Capture()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = capture
        try {
            ScamCallCheckLookups.start("cs-sip-1", unsaved(), warnAll(), lineKey = "sip:acct-cs")
            transport.started.await(5, TimeUnit.SECONDS)
            ScamCallCheckLookups.start("cs-sip-1", saved(), warnAll(), lineKey = "sip:acct-cs")
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertTrue(capture.results.isEmpty())
            assertTrue(capture.unavailable.isEmpty())
            assertTrue(ScamCallCheckLookups.startedIdentities("cs-sip-1").isEmpty())
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.endCall("cs-sip-1")
        }
    }

    @Test fun freshSavedContactNeverStartsLookupEitherLine() {
        val transport = Gated()
        val capture = Capture()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = capture
        try {
            ScamCallCheckLookups.start("cs-fresh-sim", saved(), warnAll(), lineKey = "sim:9")
            ScamCallCheckLookups.start("cs-fresh-sip", saved(), warnAll(), lineKey = "sip:acct-fresh")
            assertEquals(0, transport.gets.get())
            assertEquals(0, transport.cancelled.get())
            assertTrue(capture.results.isEmpty())
            assertTrue(ScamCallCheckLookups.startedIdentities("cs-fresh-sim").isEmpty())
            assertTrue(ScamCallCheckLookups.startedIdentities("cs-fresh-sip").isEmpty())
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.endCall("cs-fresh-sim")
            ScamCallCheckLookups.endCall("cs-fresh-sip")
        }
    }

    @Test fun contactSavedMidRingAfterDisplayNeverResurfacesVerdict() {
        val transport = Once()
        val capture = Capture()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = capture
        try {
            ScamCallCheckLookups.start("cs-disp-1", unsaved(), warnAll(), lineKey = "sim:4")
            awaitResults(capture)
            assertEquals(1, transport.gets.get())
            val carry = org.evensteven.phone.model.ScamCallCheckCarry(
                lifetimeToken = capture.results.first().lifetimeToken,
                generation = capture.results.first().lookupGeneration,
                resolvedLineKey = capture.results.first().resolvedLineKey,
                callerIdentity = capture.results.first().callerIdentityClass,
                consentGeneration = capture.results.first().consentGeneration,
                consentLine = capture.results.first().consentLine,
                digits = capture.results.first().requestedDigits,
            )
            assertTrue(ScamCallCheckLookups.reapplyVerdictStill("cs-disp-1", carry, "sim:4", "+18005550143"))
            // The contact was saved mid-ring after the verdict displayed.
            ScamCallCheckLookups.start("cs-disp-1", saved(), warnAll(), lineKey = "sim:4")
            assertEquals(1, transport.gets.get())
            assertFalse(ScamCallCheckLookups.reapplyVerdictStill("cs-disp-1", carry, "sim:4", "+18005550143"))
            assertTrue(ScamCallCheckLookups.startedIdentities("cs-disp-1").isEmpty())
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.endCall("cs-disp-1")
        }
    }
}
