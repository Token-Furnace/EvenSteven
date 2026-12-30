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
    fun `consent off per line zero while ringing store revoke fails closed zero send`() {
        val t = Counting()
        install(t, { warn("sim:1") })
        try {
            ScamCallCheckLookups.start("czl-1", caller(), warn("sim:1"), lineKey = "sim:2", token = 11L)
            assertEquals(0, t.sent.get())
            // the line's cell says warn in the snapshot but the live store revoked it
            ScamCallCheckLookups.start("czl-2", caller(), warn("sim:2"), lineKey = "sim:2", token = 12L)
            assertEquals(0, t.sent.get())
        } finally { uninstall() }
    }

    @Test
    fun `consent on only the enabled line digits while ringing`() {
        val t = Counting()
        install(t, { warn("sim:1") })
        try {
            ScamCallCheckLookups.start("con-1", caller(), warn("sim:1"), lineKey = "sim:1", token = 21L)
            assertTrue("queued", t.queued.get() >= 1)
            assertTrue("sent", t.sent.get() >= 1)
            assertEquals(listOf("12025550143"), t.digits)
            // same enabled line, SIP handle keyed consent
            val t2 = Counting()
            install(t2, { warn("sip:acct-1") })
            ScamCallCheckLookups.start("con-2", caller(), warn("sip:acct-1"), lineKey = "sip:acct-1", token = 22L)
            assertTrue("sip sent", t2.sent.get() >= 1)
            assertEquals(listOf("12025550143"), t2.digits)
        } finally { uninstall() }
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
