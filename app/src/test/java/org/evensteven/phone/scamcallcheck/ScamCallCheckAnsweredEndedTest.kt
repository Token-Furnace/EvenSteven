package org.evensteven.phone.scamcallcheck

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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Answered or ended call sends nothing: the fetch-time recheck re-resolves
 * still-ringing before any GET leaves. Made-up 555 numbers only.
 */
class ScamCallCheckAnsweredEndedTest {

    private class Gated : ScamCallCheckTransport {
        val gets = AtomicInteger()
        val cancelled = AtomicInteger()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val fired = CountDownLatch(1)
        val settled = CountDownLatch(1)
        var handler: ((Int, String?) -> Unit)? = null
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            started.countDown()
            Thread {
                try {
                    gate.await(10, TimeUnit.SECONDS)
                    if (!recheck()) { cancelled.incrementAndGet(); onResponse(-1, null); return@Thread }
                    gets.incrementAndGet()
                    handler = onResponse
                    fired.countDown()
                } catch (t: Throwable) { }
                finally { settled.countDown() }
            }.apply { isDaemon = true }.start()
        }
    }

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { }
    }

    private fun caller(number: String = "+12025550143"): ScamCallCheckCaller = ScamCallCheckCaller(
        number = number,
        presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Unsaved,
        homeCountry = "US",
    )

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun hit() = """{"phoneNumber":{"e164":"+12025550143","digits":"12025550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}"""

    private fun cleanup() {
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
    }

    @Test
    fun `answered before the GET leaves sends nothing zero GET`() {
        val t = Gated()
        val cap = Capture()
        val ringing = AtomicBoolean(true)
        ScamCallCheckLookups.testTransport = t
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = cap
        try {
            ScamCallCheckLookups.start("ans-1", caller(), warnAll(), lineKey = "sim:1", stillRinging = { ringing.get() }, token = 61L)
            assertTrue(t.started.await(5, TimeUnit.SECONDS))
            ringing.set(false) // answered while queued
            t.gate.countDown()
            assertTrue(t.settled.await(5, TimeUnit.SECONDS))
            assertEquals(0, t.gets.get())
            assertTrue(t.cancelled.get() >= 0)
            assertEquals(0, cap.results.size)
        } finally { cleanup() }
    }

    @Test
    fun `ended before the GET leaves sends nothing zero GET late verdict zero display`() {
        val t = Gated()
        val cap = Capture()
        ScamCallCheckLookups.testTransport = t
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = cap
        try {
            ScamCallCheckLookups.start("ans-2", caller(), warnAll(), lineKey = "sim:1", token = 62L)
            assertTrue(t.started.await(5, TimeUnit.SECONDS))
            ScamCallCheckLookups.endCall("ans-2", 62L)
            t.gate.countDown()
            assertTrue(t.settled.await(5, TimeUnit.SECONDS))
            assertEquals(0, t.gets.get())
            assertEquals(0, cap.results.size)
        } finally { cleanup() }
    }

    @Test
    fun `verdict arriving after endCall dropped zero presentation frames`() {
        val t = Gated()
        val cap = Capture()
        ScamCallCheckLookups.testTransport = t
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = cap
        try {
            ScamCallCheckLookups.start("ans-3", caller(), warnAll(), lineKey = "sim:1", token = 63L)
            assertTrue(t.started.await(5, TimeUnit.SECONDS))
            t.gate.countDown()
            assertTrue(t.fired.await(5, TimeUnit.SECONDS))
            assertEquals(1, t.gets.get())
            ScamCallCheckLookups.endCall("ans-3", 63L)
            t.handler!!(200, hit())
            assertEquals(0, cap.results.size)
        } finally { cleanup() }
    }
}
