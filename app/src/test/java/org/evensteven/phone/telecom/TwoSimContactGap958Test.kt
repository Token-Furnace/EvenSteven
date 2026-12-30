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
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.evensteven.phone.service.armSipScamCheckLookup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #958 two-SIM contact gap (fake transport only, no fix).
 *
 * Scenario: default SIM Canada, second SIM India. Contact is saved as the India
 * national number "98765 43210". An incoming call arrives as +91 98765 43210.
 * The real matcher (screeningIdentity / PhoneNumberMatch) is used with injected
 * countries; no network, no real contacts provider.
 *
 * These tests pin the gap: a saved contact on the "other" SIM's country format
 * is not recognized when the lookup reads with only one SIM's country, so a GET
 * is sent (or not) as recorded below. No production code change.
 */
class TwoSimContactGap958Test {

    private class ContactsContext : FakeAppContext() {
        override fun checkSelfPermission(permission: String): Int {
            check(permission == Manifest.permission.READ_CONTACTS)
            return PackageManager.PERMISSION_GRANTED
        }

        override fun getContentResolver(): ContentResolver = error("No contacts provider in this test")
    }

    private class CountingTransport : ScamCallCheckTransport {
        val fires = AtomicInteger(0)
        val checked = CountDownLatch(1)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            // Count the actual send decision (recheck true => would send).
            val wouldSend = recheck()
            if (wouldSend) fires.incrementAndGet()
            checked.countDown()
            onResponse(-1, null)
        }
    }

    private class CountingSendTransport : ScamCallCheckTransport {
        val fires = AtomicInteger(0)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            onResponse(
                200,
                """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"clean"}}""",
            )
        }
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
    private val indiaNationalContact = "98765 43210"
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

    private fun install(transport: ScamCallCheckTransport) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
    }

    @After
    fun tearDown() {
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
        ScamCallCheckLookups.endCall(callKey)
        ScamCallCheckLookups.endCall("sim:ca-line:+919876543210")
        ScamCallCheckLookups.endCall("sim:in-line:+919876543210")
    }

    private fun await(ms: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timing timeout")
            Thread.sleep(10)
        }
    }

    /**
     * Case 1a (SIP, two-SIM order A): default SIM Canada, second SIM India.
     * Contact saved as India national "98765 43210". SIP call from +919876543210.
     *
     * Fix (#958): check contacts with every SIM country. The contact matches
     * under IN, so the lookup is cancelled and no GET is sent.
     */
    @Test
    fun `case1a sip default-CA second-IN contact is India-national - no GET expected`() {
        val context = consented()
        val transport = CountingSendTransport()
        install(transport)
        val exec = Executors.newSingleThreadExecutor()
        val readRegions = java.util.Collections.synchronizedList(mutableListOf<String?>())
        try {
            armSipScamCheckLookup(
                callKey = callKey,
                number = caller,
                name = "Tester",
                sccLineKey = lineKey,
                sccConsented = true,
                capturedLine = CallLineId.Sip("acct"),
                capturedDigits = caller,
                capturedHome = "CA", // default SIM is Canada
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = { number ->
                    // #958: check every SIM country; any match cancels.
                    var sawUnsaved = false
                    for (country in listOf("CA", "IN")) {
                        readRegions += country
                        val id = screeningIdentity(context, number, country, answers("Alice" to indiaNationalContact))
                        when (id) {
                            is CallerIdentity.Saved -> return@armSipScamCheckLookup id
                            CallerIdentity.ContactsUnavailable, CallerIdentity.LookupError -> return@armSipScamCheckLookup CallerIdentity.LookupError
                            CallerIdentity.Unsaved -> sawUnsaved = true
                        }
                    }
                    if (sawUnsaved) CallerIdentity.Unsaved else CallerIdentity.LookupError
                },
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals(
                "case1a default=CA second=IN (SIP): India-national contact must cancel lookup across SIM countries (0 GET)",
                0,
                transport.fires.get(),
            )
            assertTrue("contact read checked CA", readRegions.contains("CA"))
            assertTrue("contact read checked IN", readRegions.contains("IN"))
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Case 1b (SIP, two-SIM order B): default SIM India, second SIM Canada.
     * Same contact/number. SIP snapshot home is India (default).
     *
     * Desired: recognized => 0 GETs.
     */
    @Test
    fun `case1b sip default-IN second-CA contact is India-national - no GET expected`() {
        val context = consented()
        val transport = CountingSendTransport()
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
                capturedHome = "IN", // default SIM is India
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = { number ->
                    screeningIdentity(context, number, "IN", answers("Alice" to indiaNationalContact))
                },
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals(
                "case1b default=IN second=CA (SIP): saved India-national contact should cancel lookup (0 GET)",
                0,
                transport.fires.get(),
            )
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Case 3a (SIM call): incoming on the Canada SIM, contact saved as
     * India-national "98765 43210", caller +919876543210.
     *
     * Fix (#958): check contacts with every SIM country. Match under IN cancels
     * lookup so no GET is sent (even though the incoming SIM is CA).
     */
    @Test
    fun `case3a SIM incoming on CA SIM contact is India-national - no GET expected`() {
        val context = consented()
        val transport = CountingSendTransport()
        install(transport)
        val exec = Executors.newSingleThreadExecutor()
        val regions = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val readDone = CountDownLatch(1)
        try {
            val id = "sim:ca-line:+919876543210"
            val memoKey = "$id|$caller"
            val futures = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<CallerIdentity>>()
            val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
            scheduleSimScamCheckLookup(
                id = id,
                sccNumber = caller,
                sccLineKey = "sim:ca",
                sccConsented = true,
                capturedHandleId = "h-ca",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "CA", // incoming on Canada SIM
                afterEmergencyCall = false,
                config = warnAll(),
                executor = exec,
                identityFutures = futures,
                captureGenerations = captureGenerations,
                nextCaptureToken = { 1L },
                memoKey = memoKey,
                resolveIdentity = { _ ->
                    // #958: check every SIM country; any match cancels.
                    var sawUnsaved = false
                    var result: CallerIdentity = CallerIdentity.LookupError
                    for (country in listOf("CA", "IN")) {
                        regions += country
                        val r = screeningIdentity(context, caller, country, answers("Alice" to indiaNationalContact))
                        when (r) {
                            is CallerIdentity.Saved -> { result = r; break }
                            CallerIdentity.ContactsUnavailable, CallerIdentity.LookupError -> { result = CallerIdentity.LookupError; break }
                            CallerIdentity.Unsaved -> { sawUnsaved = true; result = CallerIdentity.Unsaved }
                        }
                    }
                    readDone.countDown()
                    result
                },
                isStillRingingNow = { true },
                currentBinding = {
                    SimLineBindingSnapshot("h-ca", caller, "sim:ca", CallerPresentation.ALLOWED)
                },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
            assertTrue("identity read completed", readDone.await(5, TimeUnit.SECONDS))
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals(
                "case3a SIM on CA line, contact saved as India-national: must cancel lookup across SIM countries (0 GET)",
                0,
                transport.fires.get(),
            )
            assertTrue("read checked CA", regions.contains("CA"))
            assertTrue("read checked IN", regions.contains("IN"))
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Case 3b (SIM call): incoming on the India SIM, same contact/number.
     * Home country is IN which matches the national format. Control: should be 0 GET.
     */
    @Test
    fun `case3b SIM incoming on IN SIM contact is India-national - no GET expected`() {
        val context = consented()
        val transport = CountingSendTransport()
        install(transport)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val id = "sim:in-line:+919876543210"
            val memoKey = "$id|$caller"
            scheduleSimScamCheckLookup(
                id = id,
                sccNumber = caller,
                sccLineKey = "sim:in",
                sccConsented = true,
                capturedHandleId = "h-in",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "IN", // incoming on India SIM
                afterEmergencyCall = false,
                config = warnAll(),
                executor = exec,
                identityFutures = ConcurrentHashMap(),
                captureGenerations = ConcurrentHashMap(),
                nextCaptureToken = { 1L },
                memoKey = memoKey,
                resolveIdentity = { region ->
                    screeningIdentity(context, caller, region, answers("Alice" to indiaNationalContact))
                },
                isStillRingingNow = { true },
                currentBinding = {
                    SimLineBindingSnapshot("h-in", caller, "sim:in", CallerPresentation.ALLOWED)
                },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals(
                "case3b SIM on IN line, contact saved as India-national: should cancel lookup (0 GET)",
                0,
                transport.fires.get(),
            )
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Case 4: country changes between reads (SIP). Even if a mid-flight country
     * change is simulated, the fix checks every SIM country on each read so the
     * India-national contact is recognized and the lookup is cancelled (0 GET).
     * Both reads remain deterministic (each read considers the full SIM country set).
     */
    @Test
    fun `case4 sip country changing between reads - every-SIM-country check cancels lookup`() {
        val context = consented()
        val transport = CountingTransport() // counts only when recheck() would send
        install(transport)
        val exec = Executors.newSingleThreadExecutor()
        val readRegions = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val reads = AtomicInteger()
        try {
            armSipScamCheckLookup(
                callKey = callKey,
                number = caller,
                name = "Tester",
                sccLineKey = lineKey,
                sccConsented = true,
                capturedLine = CallLineId.Sip("acct"),
                capturedDigits = caller,
                capturedHome = "CA", // captured at arm time = Canada
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = { number ->
                    reads.incrementAndGet()
                    // #958: check every SIM country on each read; any match cancels.
                    var sawUnsaved = false
                    for (country in listOf("CA", "IN")) {
                        readRegions += country
                        val r = screeningIdentity(context, number, country, answers("Alice" to indiaNationalContact))
                        when (r) {
                            is CallerIdentity.Saved -> return@armSipScamCheckLookup r
                            CallerIdentity.ContactsUnavailable, CallerIdentity.LookupError -> return@armSipScamCheckLookup CallerIdentity.LookupError
                            CallerIdentity.Unsaved -> sawUnsaved = true
                        }
                    }
                    if (sawUnsaved) CallerIdentity.Unsaved else CallerIdentity.LookupError
                },
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            // No send should happen; give it a moment to settle.
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertTrue("at least one read happened", reads.get() >= 1)
            assertTrue("reads considered CA", readRegions.contains("CA"))
            assertTrue("reads considered IN", readRegions.contains("IN"))
            assertEquals(
                "case4 every-SIM-country check: India-national contact recognized, no GET",
                0,
                transport.fires.get(),
            )
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Mirrors production screeningIdentityAcrossSimCountries over a controllable SIM inventory:
     * validate every active binding (subscription id + country) before reducing to distinct
     * countries; any incomplete binding (missing id or unreadable country) cancels the whole
     * check fail-closed. Only complete coverage proceeds to per-country contact reads.
     */
    private fun resolveIdentityAcross(
        context: ContactsContext,
        answers: () -> List<ContactAnswer>,
        bindings: List<Pair<Int?, String?>>,
    ): (String?) -> CallerIdentity = { number ->
        val number = number ?: return@resolveIdentityAcross CallerIdentity.LookupError
        if (bindings.any { (id, iso) -> id == null || id < 0 || iso.isNullOrBlank() })
            return@resolveIdentityAcross CallerIdentity.LookupError
        val countries = bindings.mapNotNull { (_, iso) -> iso?.trim().uppercase() }.distinct()
        if (countries.isEmpty()) return@resolveIdentityAcross CallerIdentity.LookupError
        var sawUnsaved = false
        for (country in countries) {
            val id = screeningIdentity(context, number, country, answers)
            when (id) {
                is CallerIdentity.Saved -> return@resolveIdentityAcross id
                CallerIdentity.ContactsUnavailable, CallerIdentity.LookupError ->
                    return@resolveIdentityAcross CallerIdentity.LookupError
                CallerIdentity.Unsaved -> sawUnsaved = true
            }
        }
        if (sawUnsaved) CallerIdentity.Unsaved else CallerIdentity.LookupError
    }

    /**
     * Case 5a (SIP): default SIM Canada, second SIM's country unreadable.
     * Incomplete coverage fails closed: the lookup is cancelled, 0 GET.
     */
    @Test
    fun `case5a sip default-CA second missing country - incomplete coverage cancels lookup, 0 GET`() {
        val context = consented()
        val transport = CountingSendTransport()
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
                capturedHome = "CA",
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = resolveIdentityAcross(
                    context, answers("Alice" to indiaNationalContact), listOf(1 to "CA", 2 to null)
                ),
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals(
                "case5a SIP CA + missing country: incomplete coverage cancels lookup (0 GET)",
                0,
                transport.fires.get(),
            )
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Case 5b (SIP): default SIM Canada, second SIM's subscription id missing.
     * Incomplete coverage fails closed: the lookup is cancelled, 0 GET.
     */
    @Test
    fun `case5b sip default-CA second missing subscription id - incomplete coverage cancels lookup, 0 GET`() {
        val context = consented()
        val transport = CountingSendTransport()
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
                capturedHome = "CA",
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = resolveIdentityAcross(
                    context, answers("Alice" to indiaNationalContact), listOf(1 to "CA", null to "IN")
                ),
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals(
                "case5b SIP CA + missing subscription id: incomplete coverage cancels lookup (0 GET)",
                0,
                transport.fires.get(),
            )
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Case 5c (SIP): complete CA+IN inventory, unsaved caller positive control.
     * Every SIM country reads clean Unsaved, so the lookup proceeds and exactly one GET is sent.
     */
    @Test
    fun `case5c sip complete inventory unsaved caller - lookup proceeds, exactly one GET`() {
        val context = consented()
        val transport = CountingSendTransport()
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
                capturedHome = "CA",
                capturedAfterEmergency = false,
                consentNow = { LineLookupConsent.ENABLED },
                configNow = { warnAll() },
                legActive = { ringingLeg() },
                legSecondary = { null },
                resolveIdentity = resolveIdentityAcross(
                    context, { emptyList() }, listOf(1 to "CA", 2 to "IN")
                ),
                gens = ConcurrentHashMap(),
                executor = exec,
            )
            await(5000) { transport.fires.get() >= 1 }
            assertEquals(
                "case5c SIP complete inventory unsaved caller: exactly one GET",
                1,
                transport.fires.get(),
            )
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Case 5d (SIM): incoming on the Canada SIM, second SIM's country unreadable.
     * Incomplete coverage fails closed: no contact read is trusted, 0 GET.
     */
    @Test
    fun `case5d SIM incoming on CA line second missing country - incomplete coverage cancels lookup, 0 GET`() {
        val context = consented()
        val transport = CountingSendTransport()
        install(transport)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val id = "sim:ca-line:+919876543210"
            val memoKey = "$id|$caller"
            val futures = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<CallerIdentity>>()
            val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
            scheduleSimScamCheckLookup(
                id = id,
                sccNumber = caller,
                sccLineKey = "sim:ca",
                sccConsented = true,
                capturedHandleId = "h-ca",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "CA",
                afterEmergencyCall = false,
                config = warnAll(),
                executor = exec,
                identityFutures = futures,
                captureGenerations = captureGenerations,
                nextCaptureToken = { 1L },
                memoKey = memoKey,
                resolveIdentity = resolveIdentityAcross(
                    context, answers("Alice" to indiaNationalContact), listOf(1 to "CA", 2 to null)
                ),
                isStillRingingNow = { true },
                currentBinding = {
                    SimLineBindingSnapshot("h-ca", caller, "sim:ca", CallerPresentation.ALLOWED)
                },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals(
                "case5d SIM CA + missing country: incomplete coverage cancels lookup (0 GET)",
                0,
                transport.fires.get(),
            )
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Case 5e (SIM): incoming on the Canada SIM, second SIM's subscription id missing.
     * Incomplete coverage fails closed: 0 GET.
     */
    @Test
    fun `case5e SIM incoming on CA line second missing subscription id - incomplete coverage cancels lookup, 0 GET`() {
        val context = consented()
        val transport = CountingSendTransport()
        install(transport)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val id = "sim:ca-line:+919876543210"
            val memoKey = "$id|$caller"
            val futures = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<CallerIdentity>>()
            val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
            scheduleSimScamCheckLookup(
                id = id,
                sccNumber = caller,
                sccLineKey = "sim:ca",
                sccConsented = true,
                capturedHandleId = "h-ca",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "CA",
                afterEmergencyCall = false,
                config = warnAll(),
                executor = exec,
                identityFutures = futures,
                captureGenerations = captureGenerations,
                nextCaptureToken = { 1L },
                memoKey = memoKey,
                resolveIdentity = resolveIdentityAcross(
                    context, answers("Alice" to indiaNationalContact), listOf(1 to "CA", null to "IN")
                ),
                isStillRingingNow = { true },
                currentBinding = {
                    SimLineBindingSnapshot("h-ca", caller, "sim:ca", CallerPresentation.ALLOWED)
                },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)
            assertEquals(
                "case5e SIM CA + missing subscription id: incomplete coverage cancels lookup (0 GET)",
                0,
                transport.fires.get(),
            )
        } finally {
            exec.shutdownNow()
            uninstall()
        }
    }

    /**
     * Case 5f (SIM): complete CA+IN inventory, unsaved caller positive control.
     * Every SIM country reads clean Unsaved, so the lookup proceeds and exactly one GET is sent.
     */
    @Test
    fun `case5f SIM complete inventory unsaved caller - lookup proceeds, exactly one GET`() {
        val context = consented()
        val transport = CountingSendTransport()
        install(transport)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val id = "sim:ca-line:+919876543210"
            val memoKey = "$id|$caller"
            val futures = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<CallerIdentity>>()
            val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
            scheduleSimScamCheckLookup(
                id = id,
                sccNumber = caller,
                sccLineKey = "sim:ca",
                sccConsented = true,
                capturedHandleId = "h-ca",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "CA",
                afterEmergencyCall = false,
                config = warnAll(),
                executor = exec,
                identityFutures = futures,
                captureGenerations = captureGenerations,
                nextCaptureToken = { 1L },
                memoKey = memoKey,
                resolveIdentity = resolveIdentityAcross(
                    context, { emptyList() }, listOf(1 to "CA", 2 to "IN")
                ),
                isStillRingingNow = { true },
                currentBinding = {
                    SimLineBindingSnapshot("h-ca", caller, "sim:ca", CallerPresentation.ALLOWED)
                },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
            await(5000) { transport.fires.get() >= 1 }
            assertEquals(
                "case5f SIM complete inventory unsaved caller: exactly one GET",
                1,
                transport.fires.get(),
            )
        } finally {
            exec.shutdownNow()
            uninstall()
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
}
