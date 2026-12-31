package org.evensteven.phone.telecom

import android.Manifest
import android.content.ContentResolver
import android.content.pm.PackageManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.data.FakeAppContext
import org.evensteven.phone.data.RoleConsentStore
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.evensteven.phone.scamcallcheck.clearLookupHomeCountry
import org.evensteven.phone.service.armSipScamCheckLookup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1458/#958: the SIP lookup contact check reads with the same home country as
 * the lookup number, with the real matcher, India pair `98765 43210` saved /
 * `+919876543210` calling (CountryIdentityTest's own pair).
 */
class SipContactLookupCountryTest {
    private class ContactsContext : FakeAppContext() {
        override fun checkSelfPermission(permission: String): Int {
            check(permission == Manifest.permission.READ_CONTACTS)
            return PackageManager.PERMISSION_GRANTED
        }

        override fun getContentResolver(): ContentResolver = error("No contacts provider in this test")
    }

    private fun consented(): ContactsContext = ContactsContext().also { RoleConsentStore.agreeToContacts(it) }

    private fun answers(saved: Pair<String, String>): () -> List<ContactAnswer> = {
        listOf(ContactAnswer(name = saved.first, photoUri = null, number = saved.second))
    }

    private fun warnAll() = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(
            ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN,
        ),
    )

    private val caller = "+919876543210"
    private val nationalContact = "98765 43210"
    private val callKey = "sip:acct:+919876543210"
    private val lineKey = "sip:acct"

    private fun ringingLeg(): UnifiedCallInfo = UnifiedCallInfo(
        callId = callKey,
        transportType = CallTransportType.SIP,
        remoteName = "Tester",
        remoteNumber = caller,
        lineId = CallLineId.Sip("acct"),
        lineLabel = "acct",
        isIncoming = true,
        phase = CallPhase.INCOMING,
    )

    private class FiresTransport : ScamCallCheckTransport {
        val fires = AtomicInteger(0)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            onResponse(200, """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"clean"}}""")
        }
    }

    private class GateTransport : ScamCallCheckTransport {
        val asked = AtomicInteger(0)
        val sent = AtomicInteger(0)
        val checked = CountDownLatch(1)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            try {
                if (recheck()) sent.incrementAndGet()
            } finally {
                asked.incrementAndGet()
                checked.countDown()
            }
            onResponse(-1, null)
        }
    }

    private fun install(transport: ScamCallCheckTransport) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
    }

    private fun uninstall() {
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
        ScamCallCheckLookups.endCall(callKey)
    }

    private fun await(ms: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timing timeout")
            Thread.sleep(10)
        }
    }

    @Test
    fun `sip contact saved before the call cancels the lookup before any GET`() {
        val context = consented()
        val transport = FiresTransport()
        install(transport)
        val readDone = CountDownLatch(1)
        val reads = AtomicInteger()
        val regions = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val exec = Executors.newSingleThreadExecutor()
        try {
            armSipScamCheckLookup(
                callKey = callKey,
                number = caller,
                name = "Tester",
                sccLineKey = lineKey,
                sccConsented = true,
                capturedLine = CallLineId.Sip("acct"),
                capturedDigits = caller,
                capturedHome = "IN",
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = { number ->
                    regions += "IN"
                    reads.incrementAndGet()
                    readDone.countDown()
                    screeningIdentity(context, number, "IN", answers("Alice" to nationalContact))
                },
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            assertTrue("contact read completed", readDone.await(5, TimeUnit.SECONDS))
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1000)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals("saved national contact is read once with IN", 1, reads.get())
            assertEquals(listOf("IN"), regions)
            assertEquals("saved contact: nothing sent", 0, transport.fires.get())
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    @Test
    fun `sip unsaved caller positive control sends exactly one GET with the same snapshot country`() {
        val context = consented()
        val transport = FiresTransport()
        install(transport)
        val exec = Executors.newSingleThreadExecutor()
        try {
            armSipScamCheckLookup(
                callKey = callKey,
                number = caller,
                name = "Tester",
                sccLineKey = lineKey,
                sccConsented = true,
                capturedLine = CallLineId.Sip("acct"),
                capturedDigits = caller,
                capturedHome = "IN",
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = { number ->
                    screeningIdentity(context, number, "IN", { emptyList() })
                },
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            await(5000) { transport.fires.get() >= 1 }
            assertEquals("unsaved caller with the snapshot country: exactly one GET", 1, transport.fires.get())
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    @Test
    fun `sip contact saved while the lookup waits cancels before send with IN both reads`() {
        val context = consented()
        val transport = GateTransport()
        install(transport)
        val reads = AtomicInteger()
        val regions = java.util.Collections.synchronizedList(mutableListOf<String?>())
        var savedNow = false
        val exec = Executors.newSingleThreadExecutor()
        try {
            armSipScamCheckLookup(
                callKey = callKey,
                number = caller,
                name = "Tester",
                sccLineKey = lineKey,
                sccConsented = true,
                capturedLine = CallLineId.Sip("acct"),
                capturedDigits = caller,
                capturedHome = "IN",
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = { number ->
                    regions += "IN"
                    val read = reads.incrementAndGet()
                    val saved = if (read == 1) emptyList<ContactAnswer>() else answers("Alice" to nationalContact)()
                    if (read == 1) savedNow = true
                    screeningIdentity(context, number, "IN", { saved })
                },
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            assertTrue("final pre-send check completed", transport.checked.await(10, TimeUnit.SECONDS))
            assertEquals(2, reads.get())
            assertEquals(listOf("IN", "IN"), regions)
            assertEquals("the national contact saved while waiting cancels before send", 0, transport.sent.get())
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    @Test
    fun `coordinator wires one trusted home snapshot into digits and both SIP contact reads`() {
        val source = listOf(
            java.io.File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
            java.io.File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        ).first { it.exists() }.readText()
        val incoming = source.substringAfter("override fun onIncomingCall(").substringBefore("private fun leaveQuietSipCall(")
        assertTrue(
            "one trusted home snapshot, read once",
            incoming.contains("val sipHome = clearLookupHomeCountry(appContext)"),
        )
        assertFalse(
            "no second Telephony read and no takeIf fallback country",
            incoming.contains("sipLookupHome") || incoming.contains("sipContactHome") || incoming.contains("sipHomeClear"),
        )
        assertTrue(
            "the arm gates on the single snapshot",
            incoming.contains("sipHome != null"),
        )
        assertTrue(
            "digits and both contact reads use the same snapshot",
            incoming.contains("capturedHome = sipHome"),
        )
        assertTrue(
            "the lookup contact read checks every SIM country",
            incoming.contains("screeningIdentityAcrossSimCountries(appContext, number)"),
        )
        assertTrue(
            "no clear country fails the contact read closed",
            incoming.contains("if (home == null) CallerIdentity.LookupError"),
        )
    }

    @Test
    fun `clearLookupHomeCountry sends nothing while no trusted SIM country answers`() {
        // No TelephonyManager service in this test context: the lookup country is unclear.
        assertEquals(null, clearLookupHomeCountry(consented()))
    }

    @Test
    fun `sip unclear country sends nothing even when armed`() {
        val context = consented()
        val transport = FiresTransport()
        install(transport)
        val readDone = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        try {
            armSipScamCheckLookup(
                callKey = callKey,
                number = caller,
                name = "Tester",
                sccLineKey = lineKey,
                sccConsented = true,
                capturedLine = CallLineId.Sip("acct"),
                capturedDigits = caller,
                capturedHome = null,
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = { number ->
                    // production closure with no clear country: fail closed
                    readDone.countDown()
                    CallerIdentity.LookupError
                },
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            assertTrue("contact read completed", readDone.await(5, TimeUnit.SECONDS))
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1000)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals("unclear country: nothing sent", 0, transport.fires.get())
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }
}
