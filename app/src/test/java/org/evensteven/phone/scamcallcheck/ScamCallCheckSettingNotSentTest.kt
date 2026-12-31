package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.data.FakeAppContext
import org.evensteven.phone.data.RoleConsentStore
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.evensteven.phone.telecom.ContactAnswer
import org.evensteven.phone.telecom.screeningIdentity
import org.evensteven.phone.screening.CallAction
import android.content.pm.PackageManager
import org.evensteven.phone.ui.settings.LOOKUP_RULE
import org.evensteven.phone.ui.settings.lookupOnAllLines
import org.evensteven.phone.ui.settings.withLookup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** With the setting on, what still keeps a number from being sent: screening off, a line left out,
 * a contact saved in national form, a caller who turns hidden. Other cases: the other lookup tests. */
class ScamCallCheckSettingNotSentTest {
    private val on = ScreeningConfig(enabled = true, actions = ScreeningActions().withLookup(true))
    private var stored = on
    private var beforeSend: () -> Unit = {}
    private var queued = 0
    private var sent = 0

    private val transport = object : ScamCallCheckTransport {
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            queued++
            beforeSend()
            if (recheck()) sent++
            onResponse(-1, null)
        }
    }

    private fun caller(
        identity: CallerIdentity = CallerIdentity.Unsaved,
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
    ) = ScamCallCheckCaller(
        number = "+12025550143", presentation = presentation, identity = identity, homeCountry = "US",
    )

    private fun ring(callId: String, identity: CallerIdentity = CallerIdentity.Unsaved) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = { stored }
        ScamCallCheckLookups.start(callId, caller(identity), stored, lineKey = "sim:1", token = 1L)
    }

    @After
    fun tearDown() {
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
    }

    private class ContactsContext : FakeAppContext() {
        override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_GRANTED
        override fun getContentResolver() = error("No contacts provider in this test")
    }

    @Test
    fun `a contact saved in national form is not sent`() {
        val context = ContactsContext().also { RoleConsentStore.agreeToContacts(it) }
        val identity = screeningIdentity(context, "+12025550143", "US") {
            listOf(ContactAnswer(name = "Alice", photoUri = null, number = "(202) 555-0143"))
        }
        assertEquals(CallerIdentity.Saved("Alice"), identity)
        ring("contact-1", identity)
        assertEquals(0, queued)
    }

    @Test
    fun `a caller who turns hidden while the lookup waits is not sent`() {
        beforeSend = {
            ScamCallCheckLookups.start(
                "hidden-1", caller(presentation = CallerPresentation.WITHHELD), stored, lineKey = "sim:1", token = 1L,
            )
        }
        ring("hidden-1")
        assertEquals(1, queued)
        assertEquals(0, sent)
    }

    @Test
    fun `screening off sends nothing although the lookup was on before`() {
        stored = on.copy(enabled = false)
        ring("off-1")
        assertEquals(0, queued)
    }

    @Test
    fun `screening switched off while the lookup waits sends nothing`() {
        beforeSend = { stored = on.copy(enabled = false) }
        ring("off-2")
        assertEquals(1, queued)
        assertEquals(0, sent)
    }

    @Test
    fun `screening off and on again keeps a line left out`() {
        val oneOut = on.copy(actions = on.actions.with("sim:1", LOOKUP_RULE, CallAction.OFF))
        stored = oneOut.copy(enabled = false).copy(enabled = true)
        ring("out-1")
        assertEquals(0, queued)
    }

    @Test
    fun `screening on again shows and uses the earlier choice`() {
        stored = on.copy(enabled = false).copy(enabled = true)
        assertTrue(stored.actions.lookupOnAllLines())
        ring("on-1")
        assertEquals(1, sent)
    }
}
