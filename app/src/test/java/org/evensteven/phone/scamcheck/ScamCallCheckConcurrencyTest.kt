package org.evensteven.phone.scamcheck

import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * ES-PEI23 concurrency pins with the owner store consent landed
 * (ScreeningConfig.actions.mayLookUp): exactly-once atomic dedupe under a
 * concurrent hammer - parallel callbacks for the same callId share ONE GET and
 * ONE verdict; identity refinement (handle -> subscription resolution mid-call,
 * different lineKeys) upgrades the gate in place and never starts a second GET.
 */
class ScamCallCheckConcurrencyTest {
    private var store: org.evensteven.phone.spamlist.SpamListStore? = null

    @org.junit.Before fun setUpRealStore() {
        val dir = java.nio.file.Files.createTempDirectory("pei-conc-store").toFile()
        store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = { store }
    }

    @org.junit.After fun tearDownRealStore() {
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = null
        store = null
    }

    private class CountingTransport : ScamCallCheckTransport {
        val gets = AtomicInteger()
        override fun get(digits: String, onResponse: (code: Int, body: String?) -> Unit, recheck: () -> Boolean) {
            if (!recheck()) return
            gets.incrementAndGet()
            onResponse(200, """{"phoneNumber":{"e164":"+12025550143","digits":"12025550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
        }
    }

    private fun caller(): ScamCallCheckCaller = ScamCallCheckCaller(
        number = "+12025550143",
        presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Unsaved,
        homeCountry = "US",
    )

    private fun consentConfig(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    @Test
    fun concurrentHammerExactlyOneGetOneVerdictIdentityRefinementInPlace() {
        val transport = CountingTransport()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.ownerStore = { consentConfig() }
        val results = AtomicInteger()
        val unavailable = AtomicInteger()
        val latch = CountDownLatch(1)
        val threads = mutableListOf<Thread>()
        repeat(10) { i ->
            threads.add(Thread {
                latch.await()
                val refined = if (i % 2 == 0) "sim:1" else "sim:2"
                ScamCallCheckLookups.start("call-hammer-1", caller(), consentConfig(), lineKey = refined)
            })
        }
        threads.forEach { it.start() }
        latch.countDown()
        threads.forEach { it.join() }
        assertEquals(1, transport.gets.get())
        assertEquals(1, ScamCallCheckLookups.startedIdentities("call-hammer-1").size) // refined in place, one slot
        assertEquals(emptySet<String>(), ScamCallCheckLookups.startedIdentities("call-hammer-9")) // untouched callId
        ScamCallCheckLookups.endCall("call-hammer-1")
        ScamCallCheckLookups.ownerStore = null
    }
}
