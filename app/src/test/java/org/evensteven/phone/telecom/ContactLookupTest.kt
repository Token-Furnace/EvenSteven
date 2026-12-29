package org.evensteven.phone.telecom

import android.Manifest
import android.content.ContentResolver
import android.content.pm.PackageManager
import org.evensteven.phone.data.FakeAppContext
import org.evensteven.phone.data.RoleConsentStore
import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** #1458: screeningIdentity keeps only a contact answer that is the same number. */
class ContactLookupTest {
    private class ContactsContext : FakeAppContext() {
        override fun checkSelfPermission(permission: String): Int {
            check(permission == Manifest.permission.READ_CONTACTS)
            return PackageManager.PERMISSION_GRANTED
        }

        override fun getContentResolver(): ContentResolver = error("No contacts provider in this test")
    }

    private fun consented(): ContactsContext = ContactsContext().also { RoleConsentStore.agreeToContacts(it) }

    private fun answers(vararg saved: Pair<String, String>): () -> List<ContactAnswer> = {
        saved.map { (name, number) -> ContactAnswer(name = name, photoUri = null, number = number) }
    }

    private fun warnAll() = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(
            ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN,
        ),
    )

    @Test
    fun foreignAnswersAreNotTakenThroughScreeningIdentity() {
        val different = listOf(
            "+919025550112" to "19025550112",
            "+12079460126" to "442079460126",
            "+494165550174" to "4165550174",
            "+614165550172" to "14165550172",
        )
        for (region in listOf(null, "GB", "US")) {
            for ((saved, caller) in different) {
                assertEquals(
                    "$saved <- $caller ($region)",
                    CallerIdentity.Unsaved,
                    screeningIdentity(consented(), caller, region, answers("Foreign" to saved)),
                )
            }
        }
    }

    @Test
    fun genuineSavedAnswersStaySavedThroughScreeningIdentity() {
        val same = listOf(
            "+442079460123" to "442079460123",
            "+19025550113" to "19025550113",
            "(416) 555-0177" to "14165550177",
            "+14165550178" to "4165550178",
            "6010" to "6010",
        )
        for ((saved, caller) in same) {
            assertEquals(
                saved,
                CallerIdentity.Saved("Alice"),
                screeningIdentity(consented(), caller, null, answers("Alice" to saved)),
            )
        }
    }

    @Test
    fun bothSimContactReadsUseTheRealMatcherAndLineHomeCountry() {
        val caller = "+919876543210"
        val nationalContact = "98765 43210"
        var savedNow = false
        val currentAnswers = {
            if (savedNow) answers("Alice" to nationalContact)() else emptyList()
        }
        // Initial SIM identity read, then the last contact read after the call queued.
        assertEquals(
            CallerIdentity.Unsaved,
            screeningIdentity(consented(), caller, "IN", currentAnswers),
        )
        savedNow = true
        assertEquals(
            CallerIdentity.Saved("Alice"),
            screeningIdentity(consented(), caller, "IN", currentAnswers),
        )
        assertEquals(
            CallerIdentity.Unsaved,
            screeningIdentity(consented(), caller, null, answers("Alice" to nationalContact)),
        )
    }

    @Test
    fun queuedSimLookupPassesTheSameHomeCountryToBothRealContactReads() {
        val context = consented()
        val reads = AtomicInteger()
        val regions = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val requests = AtomicInteger()
        val checked = CountDownLatch(1)
        val capture = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
        val transport = object : ScamCallCheckTransport {
            override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
                try {
                    if (recheck()) requests.incrementAndGet()
                } finally {
                    checked.countDown()
                }
            }
        }
        val config = warnAll()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { config }
        ScamCallCheckLookups.listener = capture
        val executor = Executors.newSingleThreadExecutor()
        try {
            scheduleSimScamCheckLookup(
                id = "sim:india-national-contact",
                sccNumber = "+919876543210",
                sccLineKey = "sim:1",
                sccConsented = true,
                capturedHandleId = "india-handle",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "IN",
                afterEmergencyCall = false,
                config = config,
                executor = executor,
                identityFutures = ConcurrentHashMap(),
                captureGenerations = ConcurrentHashMap(),
                nextCaptureToken = { 1L },
                memoKey = "sim:india-national-contact|+919876543210",
                resolveIdentity = { region ->
                    regions += region
                    val answersNow = if (reads.incrementAndGet() == 1) emptyList()
                        else answers("Alice" to "98765 43210")()
                    screeningIdentity(context, "+919876543210", region, { answersNow })
                },
                isStillRingingNow = { true },
                currentBinding = {
                    SimLineBindingSnapshot(
                        "india-handle", "+919876543210", "sim:1", CallerPresentation.ALLOWED,
                    )
                },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
            assertEquals("final pre-send check completed", true, checked.await(5, TimeUnit.SECONDS))
            assertEquals(2, reads.get())
            assertEquals(listOf("IN", "IN"), regions)
            assertEquals("the national saved contact cancels before send", 0, requests.get())
        } finally {
            executor.shutdownNow()
            ScamCallCheckLookups.resetGatesForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
        }
    }

    @Test
    fun secondAnswerIsChosenWhenTheFirstIsAnotherNumber() {
        assertEquals(
            CallerIdentity.Saved("Right"),
            screeningIdentity(
                consented(),
                "442079460123",
                null,
                answers("Wrong" to "+12079460126", "Right" to "+442079460123"),
            ),
        )
    }

    @Test
    fun unclearNationalFormIsKeptAndLookupFailureStaysAFailure() {
        assertEquals(
            CallerIdentity.Saved("Local"),
            screeningIdentity(consented(), "442079460125", null, answers("Local" to "020 7946 0125")),
        )
        assertEquals(
            CallerIdentity.LookupError,
            screeningIdentity(consented(), "+442079460123", null) { error("provider failed") },
        )
    }
}
