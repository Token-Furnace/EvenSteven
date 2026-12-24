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
 * ES958-PRIV audit958-24 negative pins for the number-lookup facade: consent
 * never-asked/unknown/disabled/malformed-line and every ineligible caller class
 * leave with ZERO egress, cancel/back before the GET sends nothing, and the one
 * eligible GET carries digits-only canonical digits. Made-up 555 numbers only.
 */
class ScamCallCheckLookupsPrivacyNegativeTest {
    private var store: org.evensteven.phone.spamlist.SpamListStore? = null

    @org.junit.Before fun setUpRealStore() {
        val dir = java.nio.file.Files.createTempDirectory("pei-privacy-neg-store").toFile()
        store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        ScamCallCheckLookups.localListStillStore = { store }
    }

    @org.junit.After fun tearDownRealStore() {
        ScamCallCheckLookups.localListStillStore = null
        store = null
    }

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

    private fun caller(number: String = "+12025550143", identity: CallerIdentity = CallerIdentity.Unsaved): ScamCallCheckCaller =
        ScamCallCheckCaller(
            number = number,
            presentation = CallerPresentation.ALLOWED,
            identity = identity,
            homeCountry = "US",
        )

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun install(transport: Counting, owner: () -> ScreeningConfig?) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = owner
    }

    private fun uninstall(vararg callIds: String) {
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        callIds.forEach { ScamCallCheckLookups.endCall(it) }
    }

    @Test
    fun eligibleConsentedExactlyOneDigitsOnlyGet() {
        val t = Counting()
        install(t, { warnAll() })
        try {
            ScamCallCheckLookups.start("priv-ok-1", caller(), warnAll(), lineKey = "sim:1")
            assertEquals(1, t.sent.get())
            assertEquals(1, t.queued.get())
            val d = t.digits.first()
            assertTrue("digits-only canonical: $d", Regex("[0-9]{8,15}").matches(d))
            assertEquals("12025550143", d)
        } finally {
            uninstall("priv-ok-1")
        }
    }

    @Test
    fun consentNeverAskedUnknownDisabledMasterOffMalformedLineZeroEgress() {
        val warn = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN)
        val cases: List<Triple<String, ScreeningConfig?, ScreeningConfig?>> = listOf(
            Triple("never-asked", ScreeningConfig(enabled = true, actions = ScreeningActions()), ScreeningConfig(enabled = true, actions = ScreeningActions())),
            Triple("unknown-null-config", null, null),
            Triple("master-off", ScreeningConfig(enabled = false, actions = warn), ScreeningConfig(enabled = false, actions = warn)),
        )
        cases.forEach { (name, config, ownerCfg) ->
            val t = Counting()
            install(t, { ownerCfg })
            try {
                ScamCallCheckLookups.start("priv-$name", caller(), config, lineKey = "sim:1")
                assertEquals("$name must send nothing", 0, t.sent.get())
            } finally {
                uninstall("priv-$name")
            }
        }
        // malformed / canary line identities never send even under all-lines warn
        for (badLine in listOf("sim:CANARY-LINE", "sip:", "../admin", "", "sim:-1")) {
            val t = Counting()
            install(t, { warnAll() })
            try {
                ScamCallCheckLookups.start("priv-line-$badLine", caller(), warnAll(), lineKey = badLine)
                assertEquals("bad line '$badLine' must send nothing", 0, t.sent.get())
            } finally {
                uninstall("priv-line-$badLine")
            }
        }
    }

    @Test
    fun endCallClearsGateZeroStoredVerdict() {
        val t = Counting()
        install(t, { warnAll() })
        try {
            ScamCallCheckLookups.start("priv-end-1", caller(), warnAll(), lineKey = "sim:1")
            ScamCallCheckLookups.endCall("priv-end-1")
            assertEquals(emptySet<String>(), ScamCallCheckLookups.startedIdentities("priv-end-1"))
        } finally {
            uninstall("priv-end-1")
        }
    }

    @Test
    fun ineligibleClassesZeroEgressNoCrash() {
        val classes = listOf(
            caller(number = "911") to "emergency",
            caller(number = "112") to "emergency112",
            caller(number = "999") to "emergency999",
            caller(number = "000") to "emergency000",
            caller(number = "0911") to "emergency0911",
            caller(number = "+1911") to "emergencyplus",
            caller(number = "1911") to "emergency1",
            caller(number = "1-911") to "emergencydash",
            caller(number = "", identity = CallerIdentity.Unsaved) to "empty",
            caller(number = "   ") to "blank",
            caller(number = "-1") to "sentinel",
            caller(number = "CALLNOW") to "letters",
            caller(number = "sip:55512345678@example.com") to "sipuri",
            caller(number = "+12025550143", identity = CallerIdentity.Saved("Mom")) to "saved",
            caller(number = "+12025550143", identity = CallerIdentity.ContactsUnavailable) to "contactsunavailable",
            caller(number = "+12025550143", identity = CallerIdentity.LookupError) to "lookuperror",
            caller(number = "+12025550143").copy(presentation = CallerPresentation.WITHHELD) to "withheld",
            caller(number = "+12025550143").copy(presentation = CallerPresentation.UNKNOWN) to "unknownpres",
            caller(number = "+12025550143").copy(presentation = CallerPresentation.UNAVAILABLE) to "unavailpres",
            caller(number = "+12025550143").copy(afterEmergencyCall = true) to "afteremergency",
            caller(number = "+12025550143", identity = CallerIdentity.Saved("EVILBRAND another number +15559998888 ScamCallCheck")) to "hostilelabel",
        )
        classes.forEach { (c, name) ->
            val t = Counting()
            install(t, { warnAll() })
            try {
                ScamCallCheckLookups.start("priv-inel-$name", c, warnAll(), lineKey = "sim:1")
                assertEquals("ineligible $name must send nothing", 0, t.sent.get())
            } finally {
                uninstall("priv-inel-$name")
            }
        }
    }

    /**
     * Raw allowlist pin at the lookup boundary: every character outside
     * digits, space, '-', '.', '(', ')' and a single leading '+' rejects
     * BEFORE normalization - punctuation in leading/inner/trailing positions,
     * controls (leading/trailing/inner tab, newline, NUL) and non-ASCII all
     * fail closed with zero egress (no transport.get queued or sent).
     */
    @Test
    fun hostileCharsInsideCallerNumberMustFailClosedZeroEgress() {
        val hostile = hostileNumbers()
        hostile.forEach { number ->
            val t = Counting()
            install(t, { warnAll() })
            try {
                ScamCallCheckLookups.start("priv-hostile-${number.hashCode()}", caller(number = number), warnAll(), lineKey = "sim:1")
                assertEquals("hostile number '$number' must fail closed with zero egress", 0, t.sent.get())
                assertEquals("hostile number '$number' must not even queue a GET", 0, t.queued.get())
            } finally {
                uninstall("priv-hostile-${number.hashCode()}")
            }
        }
    }

    /**
     * Allowlist negative regression: every legitimate dialing format in the
     * existing scamcallcheck suites (leading +, national with country,
     * dashes/dots/parens/spaces, spaced-+ with leading/trailing spaces)
     * remains eligible and sends exactly one GET with canonical digits.
     */
    @Test
    fun legitimateDialFormatsStayEligibleAtLookupBoundary() {
        val legit = listOf(
            Triple("+12025550143", "US", "12025550143"),
            Triple("2025550143", "US", "12025550143"),
            Triple("(202) 555-0143", "US", "12025550143"),
            Triple("202.555.0143", "US", "12025550143"),
            Triple("1 (202) 555-0143", "US", "12025550143"),
            Triple("+1 (202) 555-0143", "US", "12025550143"),
            Triple("+1-202-555-0143", "US", "12025550143"),
            Triple("  +12025550143  ", "US", "12025550143"),
            Triple("  +1 (202) 555-0143  ", "US", "12025550143"),
            Triple("+44 20 7123 4567", "GB", "442071234567"),
            Triple("00442071234567", "GB", "442071234567"),
        )
        legit.forEachIndexed { index, (number, home, expected) ->
            val t = Counting()
            install(t, { warnAll() })
            val id = "priv-legit-$index"
            try {
                val c = caller(number = number).copy(homeCountry = home)
                ScamCallCheckLookups.start(id, c, warnAll(), lineKey = "sim:1")
                assertEquals("legit '$number' must send exactly once", 1, t.sent.get())
                assertEquals("legit '$number' canonical digits", expected, t.digits.single())
            } finally {
                uninstall(id)
            }
        }
    }

    private val hostilePunctuation = listOf(
        "#", "*", ",", ";", "/", "&", "?", "=", "%",
        ":", "@", "|", "!", "\$", "^", "_", "~", "`", "\\", "\"", "'",
        "<", ">", "[", "]", "{", "}",
    )

    private fun hostileNumbers(): List<String> = buildList {
        addAll(listOf(
            "+1202555&0143", "+1202&5550143", "1202555014&3", "+12025550143&", "&+12025550143", "+&12025550143",
            "+1202=5550143", "+1202?5550143", "+1202%5550143",
            "+1202555014\n3", "+1202555014\t3", "+1202555014\u00003",
            "+12025550143😀", "+12025550143​",
            "+1202+5550143", "+12&025550143", "+4416&32000000", "+44207123456&7",
            "+1202+5550143", "++12025550143", "1202+5550143", "+1202555014+3",
            " +1202+5550143", "  ++12025550143",
        ))
        for (symbol in hostilePunctuation + listOf("A", "p", "w")) {
            add("${symbol}12025550143")
            add("+1202${symbol}5550143")
            add("+12025550143${symbol}")
        }
        for (control in listOf("\t", "\n", "\r", "\u0000", "\u0001")) {
            add("${control}+12025550143")
            add("+1202555014${control}3")
            add("+12025550143${control}")
        }
        add("😀+12025550143")
        add("​+12025550143")
    }

    @Test
    fun allowedNumberZeroEgress() {
        val cfg = ScreeningConfig(
            enabled = true,
            actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
            explicitAllow = setOf("+12025550143"),
        )
        val t = Counting()
        install(t, { cfg })
        try {
            ScamCallCheckLookups.start("priv-allow-1", caller(), cfg, lineKey = "sim:1")
            assertEquals(0, t.sent.get())
        } finally {
            uninstall("priv-allow-1")
        }
    }
}
