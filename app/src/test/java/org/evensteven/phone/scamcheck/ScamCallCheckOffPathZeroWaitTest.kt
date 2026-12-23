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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ES-PEI23 RING-FOLD measured zero-wait pins: a lookup OFF / unknown /
 * unreadable line must resolve-and-return with zero added wait (measured wall
 * clock well under the 500 ms caller budget) and zero transmission even with a
 * slow transport installed - the SIP coordinator's consent-gate-first branch
 * leans on exactly this seam, and no LookupBudget/identityOf precedes it.
 * Made-up numbers (555) only.
 */
class ScamCallCheckOffPathZeroWaitTest {

    private class Slow : ScamCallCheckTransport {
        val gets = AtomicInteger()
        val latch = CountDownLatch(1)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            gets.incrementAndGet()
            try { latch.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
            onResponse(200, """{"risk":{"level":"suspicious"}}""")
        }
    }

    private fun caller(): ScamCallCheckCaller = ScamCallCheckCaller(
        number = "+12025550143",
        presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Unsaved,
        homeCountry = "US",
    )

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun off(): ScreeningConfig = ScreeningConfig(enabled = true, actions = ScreeningActions())

    @Test
    fun offUnknownUnreadableZeroWaitMeasuredZeroGet() {
        val transport = Slow()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { off() }
        try {
            val cases = listOf(
                "sim:1" to off(),            // line OFF
                "sim:unknown" to warnAll(),  // unknown sentinel never sends
                "sip:!!bad" to warnAll(),    // malformed line never sends
                null to warnAll(),           // no line at all
                null to null,                // unreadable owner store
            )
            cases.forEachIndexed { i, (lineKey, config) ->
                val started = System.nanoTime()
                ScamCallCheckLookups.start("off-zero-$i", caller(), config, lineKey = lineKey, stillRinging = { true })
                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                assertTrue("off path must return fast (measured ${elapsedMs}ms)", elapsedMs < 200L)
                assertEquals("off path must not transmit ($lineKey)", 0, transport.gets.get())
            }
        } finally {
            transport.latch.countDown()
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            listOf(0, 1, 2, 3, 4).forEach { ScamCallCheckLookups.endCall("off-zero-$it") }
        }
    }
}
