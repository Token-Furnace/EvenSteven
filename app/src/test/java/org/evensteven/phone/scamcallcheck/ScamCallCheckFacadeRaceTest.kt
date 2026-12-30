package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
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
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun caller(number: String = "+12025550143") = ScamCallCheckCaller(
        number = number,
        presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Unsaved,
        homeCountry = "US",
    )

    private fun install(transport: Fake, capture: Capture) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetGatesForTest()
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
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 222L)
            org.junit.Assert.assertTrue("gets=${t.gets} rc=${t.lastRecheck}", t.gets >= 1)
            ScamCallCheckLookups.endCall("X", 111L)
            assertEquals(setOf("sim:1"), ScamCallCheckLookups.startedIdentities("X"))
            t.handler!!(200, hit())
            assertEquals(1, cap.presentations)
            assertEquals(0, cap.unavailable)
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
            ScamCallCheckLookups.start("X", caller(), ScreeningConfig(enabled = false, actions = ScreeningActions()), lineKey = "sim:1", token = 111L)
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
            ScamCallCheckLookups.endCall("X", 333L)
            t.handler!!(200, hit())
            assertEquals(0, cap.presentations)
            assertEquals(0, cap.unavailable)
        } finally { uninstall() }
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
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 555L)
            assertEquals(before, t.gets)
            t.handler!!(200, hit())
            assertEquals(1, cap.presentations)
            assertEquals(0, cap.unavailable)
            t.handler!!(200, hit())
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
            ScamCallCheckLookups.start("X", caller(number = "+12025550144"), warnAll(), lineKey = "sim:1", token = 666L)
            assertEquals(1, t.gets)
            release.countDown()
            a.join(5_000)
            assertEquals(1, t.gets)
            t.handler!!(200, hitFor("12025550144"))
            assertEquals(1, cap.presentations)
            assertEquals(0, cap.unavailable)
            t.handler!!(200, hitFor("12025550144"))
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
            ScamCallCheckLookups.start("X", caller(number = "+12025550144"), warnAll(), lineKey = "sim:1", token = 777L)
            assertEquals(1, t.gets)
            release.countDown()
            a.join(5_000)
            assertEquals(1, t.gets)
            ScamCallCheckLookups.start("X", caller(number = "+12025550143"), warnAll(), lineKey = "sim:1", token = 777L)
            assertEquals(2, t.gets)
            t.handler!!(200, hitFor("12025550143"))
            assertEquals(1, cap.presentations)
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
            assertTrue(aParked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            ScamCallCheckLookups.start("X", caller(), warnAll(), lineKey = "sim:1", token = 222L)
            assertTrue("B lookup queued", t.gets >= 1)
            bDone.countDown()
            a.join(5_000)
            val getsAfter = t.gets
            t.handler!!(200, hit())
            assertEquals(1, cap.presentations)
            assertEquals(0, cap.unavailable)
            t.handler!!(200, hit())
            assertEquals(1, cap.presentations)
            assertEquals(getsAfter, t.gets)
        } finally {
            ScamCallCheckLookups.testPauseBeforeStartLookup = null
            uninstall()
        }
    }
}
