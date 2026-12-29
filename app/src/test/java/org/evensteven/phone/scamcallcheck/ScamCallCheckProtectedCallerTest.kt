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
 * Saved protected caller sends zero GETs; a contact saved mid-ring cancels the
 * queued lookup with zero transmission and zero display. Made-up 555 numbers.
 */
class ScamCallCheckProtectedCallerTest {

    private class Gated : ScamCallCheckTransport {
        val gets = AtomicInteger()
        val cancelled = AtomicInteger()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val settled = CountDownLatch(1)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            started.countDown()
            Thread {
                try {
                    gate.await(10, TimeUnit.SECONDS)
                    if (!recheck()) { cancelled.incrementAndGet(); onResponse(-1, null); return@Thread }
                    gets.incrementAndGet()
                    onResponse(200, """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
                } catch (t: Throwable) { }
                finally { settled.countDown() }
            }.apply { isDaemon = true }.start()
        }
    }

    private class Counting : ScamCallCheckTransport {
        val gets = AtomicInteger()
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            gets.incrementAndGet()
            onResponse(200, """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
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
    fun `saved protected caller zero GET no lookup no unavailable`() {
        val t = Counting()
        val cap = Capture()
        ScamCallCheckLookups.testTransport = t
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = cap
        try {
            ScamCallCheckLookups.start("prot-1", saved(), warnAll(), lineKey = "sim:1", token = 71L)
            assertEquals(0, t.gets.get())
            assertTrue(cap.results.isEmpty())
            assertTrue(cap.unavailable.isEmpty())
            assertTrue(ScamCallCheckLookups.startedIdentities("prot-1").isEmpty())
        } finally { cleanup() }
    }

    /** Both lists, each filled before the call and each only while the lookup waits to be sent. */
    @Test
    fun `allowed or blocked number is never sent, also when added just before sending`() {
        val number = setOf("+18005550143")
        val lists = listOf<Pair<String, (ScreeningConfig) -> ScreeningConfig>>(
            "no list" to { it },
            "allowed" to { it.copy(explicitAllow = number) },
            "blocked" to { it.copy(explicitDeny = number) },
        )
        for ((name, listed) in lists) for (justBefore in listOf(false, true)) {
            val sent = AtomicInteger(0)
            val asked = AtomicInteger(0)
            var stored = if (justBefore) warnAll() else listed(warnAll())
            ScamCallCheckLookups.testTransport = object : ScamCallCheckTransport {
                override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
                    asked.incrementAndGet()
                    stored = listed(warnAll())
                    if (recheck()) sent.incrementAndGet()
                }
            }
            ScamCallCheckLookups.resetGatesForTest()
            ScamCallCheckLookups.ownerStore = { stored }
            try {
                ScamCallCheckLookups.start(
                    "prot-lists", unsaved(), stored, lineKey = "sip:acct-prot", token = 74L,
                    resolveIdentity = { CallerIdentity.Unsaved },
                )
                val case = "$name, just before=$justBefore"
                assertEquals(case, if (name == "no list") 1 else 0, sent.get())
                // On a list before the call: not even queued. Added later: queued, then stopped by the last check.
                assertEquals(case, if (name == "no list" || justBefore) 1 else 0, asked.get())
            } finally { cleanup() }
        }
    }

    @Test
    fun `contact saved mid-ring cancels queued lookup zero transmission zero display`() {
        val t = Gated()
        val cap = Capture()
        ScamCallCheckLookups.testTransport = t
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = cap
        try {
            ScamCallCheckLookups.start("prot-2", unsaved(), warnAll(), lineKey = "sim:1", token = 72L)
            assertTrue(t.started.await(5, TimeUnit.SECONDS))
            ScamCallCheckLookups.start("prot-2", saved(), warnAll(), lineKey = "sim:1", token = 72L)
            t.gate.countDown()
            assertTrue(t.settled.await(5, TimeUnit.SECONDS))
            assertEquals(0, t.gets.get())
            assertTrue(cap.results.isEmpty())
            assertTrue(cap.unavailable.isEmpty())
            assertTrue(ScamCallCheckLookups.startedIdentities("prot-2").isEmpty())
        } finally { cleanup() }
    }

    @Test
    fun `contact saved mid-ring sip line cancels queued lookup zero transmission`() {
        val t = Gated()
        val cap = Capture()
        ScamCallCheckLookups.testTransport = t
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = cap
        try {
            ScamCallCheckLookups.start("prot-3", unsaved(), warnAll(), lineKey = "sip:acct-prot", token = 73L)
            assertTrue(t.started.await(5, TimeUnit.SECONDS))
            ScamCallCheckLookups.start("prot-3", saved(), warnAll(), lineKey = "sip:acct-prot", token = 73L)
            t.gate.countDown()
            assertTrue(t.settled.await(5, TimeUnit.SECONDS))
            assertEquals(0, t.gets.get())
            assertTrue(cap.results.isEmpty())
            assertTrue(ScamCallCheckLookups.startedIdentities("prot-3").isEmpty())
        } finally { cleanup() }
    }
}
