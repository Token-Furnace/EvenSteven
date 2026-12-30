package org.evensteven.phone.telecom

import org.evensteven.phone.data.*
import org.evensteven.phone.model.*
import org.evensteven.phone.EvenStevenApp
import android.telecom.PhoneAccountHandle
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
class Real958Test {

    private class ContactsContext : FakeAppContext() {
        lateinit var app: EvenStevenApp
        override fun getApplicationContext() = app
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


    @Test fun savedOtherCountry() = runCase("IN",true,false,0)
    @Test fun unsavedPositive() = runCase("IN",false,false,1)
    @Test fun missingIso() = runCase(null,true,false,0)
    @Test fun lostMappingSaved() = runCase("IN",true,true,0)
    @Test fun metadataLostSaved() = runCase("IN",true,false,0,metadata=true)
    @Test fun malformedControl() = runCase("IN",false,false,0,line="sim:ca")
    private fun runCase(iso:String?,saved:Boolean,lost:Boolean,expected:Int,metadata:Boolean=false,line:String="sim:1") {
        val factory=Class.forName("sun.misc.Unsafe")
        val allocator=factory.getDeclaredField("theUnsafe").apply{ isAccessible=true }.get(null)
        fun instance(type:Class<*>)=factory.getMethod("allocateInstance",Class::class.java).invoke(allocator,type)
        val repo=instance(SimRepository::class.java) as SimRepository
        val app=instance(EvenStevenApp::class.java) as EvenStevenApp
        val voice=listOf(VoiceSubscription(1,0,"CA",0),VoiceSubscription(2,1,"IN",0))
        val handles=voice.take(if(lost) 1 else 2).map { it.label to it.id }
        val lines=matchSubscriptions(handles,voice).map { (h,v) ->
            BoundSimLine(SimLineDescriptor(CallLineId.Sim("test","phone","id"+v.id,0),v.slot,"test",homeCountry=if(v.id==1)"CA" else iso),instance(PhoneAccountHandle::class.java) as PhoneAccountHandle,v.id)
        }
        val inventory=inventoryFor(if(metadata) lines.take(1) else lines,if(metadata) "Phone account metadata unavailable" else null,metadata,coverageUncertain = lost || metadata)
        SimRepository::class.java.getDeclaredField("inventory").apply { isAccessible=true }.set(repo,kotlinx.coroutines.flow.MutableStateFlow(inventory))
        EvenStevenApp::class.java.getDeclaredField("simRepository").apply { isAccessible=true }.set(app,repo)
        val context=ContactsContext().apply {this.app=app}
        RoleConsentStore.agreeToContacts(context)
        val reads=AtomicInteger()
        val countries=simLookupHomeCountries(context)
        val resolver:(String?)->CallerIdentity={ screeningIdentityAcrossSimCountries(context,caller) {
            reads.incrementAndGet()
            if(saved) answers("Alice" to indiaNationalContact)() else emptyList()
        } }
        val direct=resolver(null)
        println("line=$line metadata=$metadata lost=$lost saved=$saved countries=$countries identity=$direct active=2 lines="+lines.size)
        if(iso==null) assertTrue(direct is CallerIdentity.LookupError)
        if(!metadata && !lost && saved && iso!=null) assertTrue(direct is CallerIdentity.Saved)
        if(!saved) assertTrue(direct is CallerIdentity.Unsaved)
        reads.set(0)
        val transport=CountingTransport()
        install(transport)
        val exec=Executors.newSingleThreadExecutor()
        try {
            val id = "sim:ca-line:+919876543210"
            val memoKey = "$id|$caller"
            val futures = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<CallerIdentity>>()
            val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
            scheduleSimScamCheckLookup(
                id = id,
                sccNumber = caller,
                sccLineKey = line,
                sccConsented = countries != null,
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
                resolveIdentity = resolver,
                isStillRingingNow = { true },
                currentBinding = {
                    SimLineBindingSnapshot("h-ca", caller, line, CallerPresentation.ALLOWED)
                },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
            val graceEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
            while (System.nanoTime() < graceEnd && transport.fires.get() == 0) Thread.sleep(10)

            println("recheckReached="+(transport.checked.count==0L)+" resolver reads="+reads.get()+" GET="+transport.fires.get())
            if(countries!=null) assertTrue(reads.get()>0)
            assertEquals(expected,transport.fires.get())
        } finally { exec.shutdownNow() }
    }
}
