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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Consent gate: OFF/unknown/unreadable consent sends ZERO requests even while
 * the call rings, and with consent ON only the enabled line's digits leave
 * while ringing. Made-up 555 numbers only.
 */
class ScamCallCheckConsentZeroGetTest {

    private class Counting : ScamCallCheckTransport {
        val queued = AtomicInteger()
        val sent = AtomicInteger()
        val digits = mutableListOf<String>()
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            queued.incrementAndGet()
            this.digits.add(digits)
            if (recheck()) {
                sent.incrementAndGet()
                onResponse(200, """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
            } else {
                onResponse(-1, null)
            }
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

    private fun warn(line: String): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(line, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun install(transport: Counting, owner: () -> ScreeningConfig?) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = owner
        ScamCallCheckLookups.listener = Capture()
    }

    private fun uninstall() {
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
    }

    @Test
    fun `consent off sends zero requests even when calls ring`() {
        val t = Counting()
        install(t, { warnAll().copy(enabled = false) })
        try {
            ScamCallCheckLookups.start("cz-1", caller(), warnAll().copy(enabled = false), lineKey = "sim:1", token = 1L)
            ScamCallCheckLookups.start("cz-2", caller(), ScreeningConfig(enabled = true, actions = ScreeningActions()), lineKey = "sim:1", token = 2L)
            ScamCallCheckLookups.start("cz-3", caller(), null, lineKey = "sim:1", token = 3L)
            ScamCallCheckLookups.start("cz-4", caller(), warnAll(), lineKey = null, token = 4L)
            ScamCallCheckLookups.start("cz-5", caller(), warnAll(), lineKey = "", token = 5L)
            ScamCallCheckLookups.start("cz-6", caller(), warnAll(), lineKey = "sim-slot:1", token = 6L)
            ScamCallCheckLookups.start("cz-7", caller(), warnAll(), lineKey = "sim:unknown", token = 7L)
            ScamCallCheckLookups.start("cz-8", caller(), warnAll(), lineKey = "sip:", token = 8L)
            ScamCallCheckLookups.start("cz-9", caller(), warnAll(), lineKey = "screening", token = 9L)
            assertEquals(0, t.queued.get())
            assertEquals(0, t.sent.get())
        } finally { uninstall() }
    }

    @Test
    fun `a stored line warning never overrides the lookup switch at start or just before send`() {
        for (line in listOf("sim:1", "sip:acct-1")) {
            val stale = warn(line)
            val t = Counting()
            install(t, { stale })
            try {
                ScamCallCheckLookups.start("stale-$line", caller(), stale, lineKey = line, token = 9L)
                assertEquals("switch off at start on $line", 0, t.queued.get())
                ScamCallCheckLookups.start("revoked-$line", caller(), warnAll(), lineKey = line, token = 10L)
                assertEquals("switch off before send on $line", 0, t.sent.get())
            } finally { uninstall() }
        }
    }

    @Test
    fun `consent off per line zero while ringing store revoke fails closed zero send`() {
        val t = Counting()
        val off = warnAll().copy(actions = warnAll().actions.with("sim:2", CallRule.lookup("scamcallcheck"), CallAction.OFF))
        install(t, { off })
        try {
            ScamCallCheckLookups.start("czl-1", caller(), off, lineKey = "sim:2", token = 11L)
            assertEquals(0, t.queued.get())
            // The snapshot allowed this line, but the live owner store no longer does.
            ScamCallCheckLookups.start("czl-2", caller(), warnAll(), lineKey = "sim:2", token = 12L)
            assertEquals(0, t.sent.get())
        } finally { uninstall() }
    }

    @Test
    fun `enabled SIM and SIP lines send only their digits while ringing`() {
        for (line in listOf("sim:1", "sip:acct-1")) {
            val t = Counting()
            install(t, { warnAll() })
            try {
                ScamCallCheckLookups.start("enabled-$line", caller(), warnAll(), lineKey = line, token = 21L)
                assertEquals(1, t.sent.get())
                assertEquals(listOf("12025550143"), t.digits)
            } finally { uninstall() }
        }
    }

    @Test
    fun `all lines warn but line off fails closed zero`() {
        val t = Counting()
        val off = warnAll().copy(actions = warnAll().actions.with("sim:1", CallRule.lookup("scamcallcheck"), CallAction.OFF))
        install(t, { off })
        try {
            ScamCallCheckLookups.start("clo-1", caller(), off, lineKey = "sim:1", token = 31L)
            assertEquals(0, t.queued.get())
            ScamCallCheckLookups.start("clo-2", caller(), off, lineKey = "sim:2", token = 32L)
            assertTrue("other line", t.queued.get() >= 1)
        } finally { uninstall() }
    }

    @Test
    fun `unknown or unreadable owner store fails closed zero never send`() {
        val t = Counting()
        install(t, { null })
        try {
            ScamCallCheckLookups.start("unr-1", caller(), warnAll(), lineKey = "sim:1", token = 41L)
            assertEquals(0, t.sent.get())
        } finally { uninstall() }
        val t2 = Counting()
        install(t2, { throw RuntimeException("store gone") })
        try {
            ScamCallCheckLookups.start("unr-2", caller(), warnAll(), lineKey = "sim:1", token = 42L)
            assertEquals(0, t2.sent.get())
        } finally { uninstall() }
    }
}
