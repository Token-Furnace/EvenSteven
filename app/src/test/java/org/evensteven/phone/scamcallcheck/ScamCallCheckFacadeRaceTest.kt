package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 ENGINE RACE FIX facade-layer regression through the public
 * ScamCallCheckLookups path: reused-id stale endCall / stale cancel are
 * compare-before-remove no-ops, the new call's gate and pending survive, the
 * chip presents exactly once, the old call's result is discarded, and a late
 * response after the end renders zero presentation frames (on-time exactly 1).
 * Made-up numbers only.
 */
class ScamCallCheckFacadeRaceTest {

    private var store: org.evensteven.phone.spamlist.SpamListStore? = null

    @org.junit.Before fun setUpRealStore() {
        val dir = java.nio.file.Files.createTempDirectory("pei-facaderace-store").toFile()
        store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = { store }
    }

    @org.junit.After fun tearDownRealStore() {
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = null
        store = null
    }

    private class Fake : ScamCallCheckTransport {
        var handler: ((code: Int, body: String?) -> Unit)? = null
        var gets = 0
        var lastRecheck: Boolean? = null
        override fun get(digits: String, onResponse: (code: Int, body: String?) -> Unit, recheck: () -> Boolean) {
            lastRecheck = try { recheck() } catch (t: Throwable) { null }
            if (lastRecheck != true) { onResponse(-1, null); return }
            gets++
            handler = onResponse
        }
    }

    private class Capture : ScamCallCheckListener {
        var presentations = 0
        var unavailable = 0
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { presentations++ }
        override fun onLookupUnavailable(callId: String) { unavailable++ }
    }

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, org.evensteven.phone.screening.CallRule.lookup("scamcallcheck"), org.evensteven.phone.screening.CallAction.WARN),
    )

    private fun caller(number: String = "+12025550143") = ScamCallCheckCaller(
        number = number,
        presentation = org.evensteven.phone.screening.CallerPresentation.ALLOWED,
        identity = org.evensteven.phone.screening.CallerIdentity.Unsaved,
        homeCountry = "US",
    )

    private fun install(transport: Fake, capture: Capture) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = capture
    }

    private fun uninstall() {
        ScamCallCheckLookups.testPauseBeforeStartLookup = null
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
    }

    private fun hit() = """{"phoneNumber":{"e164":"+12025550143","digits":"12025550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}"""

    private fun hitFor(digits: String) = """{"phoneNumber":{"e164":"+$digits","digits":"$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}"""

    @Test
    fun `facade R1 stale endCall old token after reused id new token no-op new call survives chip exactly once`() {
        val t = Fake()
        val cap = Capture()
        install(t, cap)
        try {
            // new call B owns id X with its token; lookup queued
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 222L)
            org.junit.Assert.assertTrue("gets=${t.gets} rc=${t.lastRecheck}", t.gets >= 1)
            // stale endCall input: OLD call A's token fires late against B's current entry
            ScamCallCheckLookups.endCall("X", 111L)
            // compare-before-remove no-op: B's gate still stands
            assertEquals(setOf("sim:1"), ScamCallCheckLookups.startedIdentities("X"))
            // B still eligible: its lookup proceeds and the chip presents exactly once
            t.handler!!(200, hit())
            assertEquals(1, cap.presentations)
            assertEquals(0, cap.unavailable)
            // old A's result discarded: a replay of the delivered pair renders nothing new
            t.handler!!(200, hit())
            assertEquals(1, cap.presentations)
        } finally { uninstall() }
    }

    @Test
    fun `facade R1 stale cancelQueued old token never touches current entry never forwards stale token engine removal`() {
        val t = Fake()
        val cap = Capture()
        install(t, cap)
        try {
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 222L)
            org.junit.Assert.assertTrue("gets=${t.gets} rc=${t.lastRecheck}", t.gets >= 1)
            // consent-OFF start attempt carrying the OLD call A's token: cancelQueued stale input
            ScamCallCheckLookups.start("X", caller(), ScreeningConfig(enabled = false, actions = ScreeningActions()), lineKey = "sim:1", token = 111L)
            // no-op: B's gate and pending untouched
            assertEquals(setOf("sim:1"), ScamCallCheckLookups.startedIdentities("X"))
            t.handler!!(200, hit())
            assertEquals(1, cap.presentations)
        } finally { uninstall() }
    }

    @Test
    fun `facade R2 late response after end zero presentation frames on-time exactly one`() {
        val t = Fake()
        val cap = Capture()
        install(t, cap)
        try {
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 333L)
            assertTrue(t.gets >= 1)
            ScamCallCheckLookups.endCall("X", 333L) // the end wins before delivery
            t.handler!!(200, hit()) // late response after end: delivery attempt
            assertEquals(0, cap.presentations)
            assertEquals(0, cap.unavailable)
        } finally { uninstall() }
        // on-time exactly one without the end
        val t2 = Fake()
        val cap2 = Capture()
        install(t2, cap2)
        try {
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 444L)
            t2.handler!!(200, hit())
            assertEquals(1, cap2.presentations)
        } finally { uninstall() }
    }

    @Test
    fun `duplicate same-call start same token suppressed exactly one GET one chip prod duplicate suppression retained`() {
        val t = Fake()
        val cap = Capture()
        install(t, cap)
        try {
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 555L)
            assertTrue(t.gets >= 1)
            val before = t.gets
            // same call instance duplicate start (same token): suppressed - no second GET
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 555L)
            assertEquals(before, t.gets)
            t.handler!!(200, hit())
            assertEquals(1, cap.presentations)
            assertEquals(0, cap.unavailable)
            t.handler!!(200, hit()) // replay of delivered pair: no double
            assertEquals(1, cap.presentations)
        } finally { uninstall() }
    }

    @Test
    fun `review case1 same-token changed-digits A paused refine B supersede A zero GET display B exactly once B digits`() {
        val t = Fake()
        val cap = Capture()
        install(t, cap)
        val aParked = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        ScamCallCheckLookups.testPauseBeforeStartLookup = {
            aParked.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        try {
            val a = Thread {
                ScamCallCheckLookups.start("X", caller(number = "+12025550143"), warnAll(), lineKey = "sim:1", token = 666L)
            }.apply { isDaemon = true }
            a.start()
            assertTrue(aParked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // B same token, changed digits: supersede path, exactly one lookup under B digits
            ScamCallCheckLookups.start("X", caller(number = "+12025550144"), warnAll(), lineKey = "sim:1", token = 666L)
            assertEquals(1, t.gets) // B lookup queued exactly once
            release.countDown()
            a.join(5_000)
            assertEquals(1, t.gets) // A contributed zero GET attempts
            t.handler!!(200, hitFor("12025550144"))
            assertEquals(1, cap.presentations) // B chip exactly once with B digits
            assertEquals(0, cap.unavailable)
            t.handler!!(200, hitFor("12025550144")) // replay no double
            assertEquals(1, cap.presentations)
        } finally {
            ScamCallCheckLookups.testPauseBeforeStartLookup = null
            uninstall()
        }
    }

    @Test
    fun `review case2 A-B-A refine B then back-to-A original A aborts final proceeds exactly once`() {
        val t = Fake()
        val cap = Capture()
        install(t, cap)
        val aParked = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        ScamCallCheckLookups.testPauseBeforeStartLookup = {
            aParked.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        try {
            val a = Thread {
                ScamCallCheckLookups.start("X", caller(number = "+12025550143"), warnAll(), lineKey = "sim:1", token = 777L)
            }.apply { isDaemon = true }
            a.start()
            assertTrue(aParked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // refine B changed digits supersede
            ScamCallCheckLookups.start("X", caller(number = "+12025550144"), warnAll(), lineKey = "sim:1", token = 777L)
            assertEquals(1, t.gets)
            release.countDown()
            a.join(5_000)
            assertEquals(1, t.gets) // original A aborted zero GET (content stamp advanced)
            // back-to-A contents: supersede again, cancels B pending, final proceeds once
            ScamCallCheckLookups.start("X", caller(number = "+12025550143"), warnAll(), lineKey = "sim:1", token = 777L)
            assertEquals(2, t.gets) // B once + final once; A zero
            t.handler!!(200, hitFor("12025550143"))
            assertEquals(1, cap.presentations) // exactly one chip: the final, B cancelled zero display
            assertEquals(0, cap.unavailable)
        } finally {
            ScamCallCheckLookups.testPauseBeforeStartLookup = null
            uninstall()
        }
    }

    @Test
    fun `pending-overwrite stale A paused after preGate B owns id A aborts before write B once chip once`() {
        val t = Fake()
        val cap = Capture()
        install(t, cap)
        val aParked = java.util.concurrent.CountDownLatch(1)
        val bDone = java.util.concurrent.CountDownLatch(1)
        ScamCallCheckLookups.testPauseBeforeStartLookup = {
            aParked.countDown()
            bDone.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        try {
            val a = Thread {
                ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 111L)
            }.apply { isDaemon = true }
            a.start()
            assertTrue(aParked.await(5, java.util.concurrent.TimeUnit.SECONDS)) // A parked at the seam after preGate, before the engine write
            // B reuses the same id and registers while A is parked
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 222L)
            assertTrue("B lookup queued", t.gets >= 1)
            bDone.countDown()
            a.join(5_000)
            // A aborted before the engine write: zero further GET attempts from A
            val getsAfter = t.gets
            t.handler!!(200, hit())
            assertEquals(1, cap.presentations) // B chip exactly once
            assertEquals(0, cap.unavailable)
            t.handler!!(200, hit()) // replay no double
            assertEquals(1, cap.presentations)
            assertEquals(getsAfter, t.gets)
        } finally {
            ScamCallCheckLookups.testPauseBeforeStartLookup = null
            uninstall()
        }
    }
}
