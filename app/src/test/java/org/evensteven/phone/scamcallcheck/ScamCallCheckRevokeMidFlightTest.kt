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

/**
 * Consent revoked mid-flight cancels: zero GET after the revoke, and a stale
 * verdict that arrives after the revoke is discarded with zero display.
 * Made-up 555 numbers only.
 */
class ScamCallCheckRevokeMidFlightTest {

    private class Gated : ScamCallCheckTransport {
        val gets = AtomicInteger()
        val cancelled = AtomicInteger()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val released = CountDownLatch(1)
        var handler: ((Int, String?) -> Unit)? = null
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            started.countDown()
            Thread {
                try {
                    gate.await(10, TimeUnit.SECONDS)
                    if (!recheck()) { cancelled.incrementAndGet(); onResponse(-1, null); return@Thread }
                    gets.incrementAndGet()
                    handler = onResponse
                    released.countDown()
                } catch (t: Throwable) { }
            }.apply { isDaemon = true }.start()
        }
    }

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        val unavailable = mutableListOf<String>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { unavailable.add(callId) }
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

    private fun revoked(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions(),
    )

    private fun hit() = """{"phoneNumber":{"e164":"+12025550143","digits":"12025550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}"""

    @Test
    fun `consent revoked mid-flight cancels zero GET after revoke stale verdict discarded`() {
        val t = Gated()
        val cap = Capture()
        ScamCallCheckLookups.testTransport = t
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = cap
        try {
            ScamCallCheckLookups.start("rev-1", caller(), warnAll(), lineKey = "sim:1", token = 51L)
            assertTrue(t.started.await(5, TimeUnit.SECONDS))
            // consent revoked while the fetch is queued, before the GET leaves
            ScamCallCheckLookups.ownerStore = { revoked() }
            t.gate.countDown()
            assertTrue(t.released.await(2, TimeUnit.SECONDS) || t.cancelled.get() > 0)
            assertEquals(0, t.gets.get())
            assertTrue(cap.results.isEmpty())
        } finally {
            ScamCallCheckLookups.resetGatesForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
        }
    }

    @Test
    fun `number allowed while the lookup is queued is not sent`() {
        val t = Gated()
        val cap = Capture()
        ScamCallCheckLookups.testTransport = t
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = cap
        try {
            ScamCallCheckLookups.start("allow-1", caller(), warnAll(), lineKey = "sim:1", token = 53L)
            assertTrue(t.started.await(5, TimeUnit.SECONDS))
            ScamCallCheckLookups.ownerStore = { warnAll().copy(explicitAllow = setOf("+12025550143")) }
            t.gate.countDown()
            assertTrue(t.released.await(2, TimeUnit.SECONDS) || t.cancelled.get() > 0)
            assertEquals(0, t.gets.get())
            assertTrue(cap.results.isEmpty())
        } finally {
            ScamCallCheckLookups.resetGatesForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
        }
    }

    @Test
    fun `verdict already fetched before revoke discarded stale zero display after revoke`() {
        val t = Gated()
        val cap = Capture()
        ScamCallCheckLookups.testTransport = t
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = cap
        try {
            ScamCallCheckLookups.start("rev-2", caller(), warnAll(), lineKey = "sim:1", token = 52L)
            assertTrue(t.started.await(5, TimeUnit.SECONDS))
            t.gate.countDown()
            assertTrue(t.released.await(5, TimeUnit.SECONDS))
            assertEquals(1, t.gets.get())
            // consent revoked before the response arrives
            ScamCallCheckLookups.ownerStore = { revoked() }
            t.handler!!(200, hit())
            assertEquals(0, cap.results.size)
            assertEquals(0, cap.unavailable.size)
        } finally {
            ScamCallCheckLookups.resetGatesForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
        }
    }
}
