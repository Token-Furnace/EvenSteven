package org.evensteven.phone.data

import android.Manifest
import android.content.ContentResolver
import android.content.pm.PackageManager
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.IncomingSms
import org.evensteven.phone.screening.ScreeningDecision
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.screening.SmsScreeningConfig
import org.evensteven.phone.sms.eligibility.toScreeningIdentity
import org.evensteven.smsinbound.toSenderContactOutcome
import org.evensteven.smsprovider.ContactResult
import org.evensteven.phone.sms.eligibility.smsAlertModeFor
import org.evensteven.phone.telecom.screeningIdentity
import org.evensteven.phone.telecom.callLogAccessAllowed
import org.evensteven.phone.ui.loadDeviceContacts
import org.evensteven.smsinbound.InboundAlertMode
import org.evensteven.smsinbound.SenderContactOutcome
import org.evensteven.smsinbound.decideInboundAlert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactsConsentTest {
    private val context = object : FakeAppContext() {
        var granted = true
        var providerAttempts = 0

        override fun checkSelfPermission(permission: String): Int {
            check(permission == Manifest.permission.READ_CONTACTS)
            return if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }

        override fun getContentResolver(): ContentResolver {
            providerAttempts++
            error("No contacts provider in this test")
        }
    }

    @Test
    fun notNowWithAndroidGrantMakesNoDirectoryQuery() {
        RoleConsentStore.setAnswer(context, RoleConsent.CALLS, false)
        RoleConsentStore.setAnswer(context, RoleConsent.TEXTS, false)
        assertTrue(context.granted)
        loadDeviceContacts(context)
        assertEquals(CallerIdentity.ContactsUnavailable, screeningIdentity(context, "5550100"))
        assertEquals(0, context.providerAttempts)
        RoleConsentStore.agreeToContacts(context)
        loadDeviceContacts(context)
        assertTrue(context.providerAttempts > 0)
    }

    @Test
    fun permissionAloneAndLegacyRoleAgreementsNeverOpenTheDirectory() {
        context.getSharedPreferences("role_consent", 0).edit()
            .putBoolean("CALLS", true).putBoolean("TEXTS", true).apply()
        assertFalse(RoleConsentStore.isAgreed(context, RoleConsent.CALLS))
        assertFalse(RoleConsentStore.contactsAccess(context))
        assertEquals(CallerIdentity.ContactsUnavailable, screeningIdentity(context, "5550100"))
        loadDeviceContacts(context)
        assertEquals(0, context.providerAttempts)

        RoleConsentStore.agreeToContacts(context)
        loadDeviceContacts(context)
        assertTrue(context.providerAttempts > 0)
        context.granted = false
        context.providerAttempts = 0
        loadDeviceContacts(context)
        assertEquals(0, context.providerAttempts)
    }

    @Test
    fun anAnswerOnTheScreenIsRememberedButOpensNoData() {
        // #1605: an Agree from before the screen named contacts does not count.
        context.getSharedPreferences("role_consent", 0).edit().putBoolean("CALLS", true).apply()
        assertFalse(RoleConsentStore.agreedOnScreen(context, RoleConsent.CALLS))
        RoleConsentStore.setAnswer(context, RoleConsent.CALLS, true)
        assertTrue(RoleConsentStore.agreedOnScreen(context, RoleConsent.CALLS))
        assertFalse(RoleConsentStore.agreedOnScreen(context, RoleConsent.TEXTS))
        assertFalse(RoleConsentStore.contactsAccess(context))
        RoleConsentStore.setAnswer(context, RoleConsent.CALLS, false)
        assertFalse(RoleConsentStore.agreedOnScreen(context, RoleConsent.CALLS))
    }

    @Test
    fun roleHeldContactsAccessWorksAndRoleLossStopsIt() {
        assertTrue(contactsAccessForRoles(explicitContacts = false, phoneRoleHeld = true, smsRoleHeld = false))
        assertTrue(contactsAccessForRoles(explicitContacts = false, phoneRoleHeld = false, smsRoleHeld = true))
        assertFalse(contactsAccessForRoles(explicitContacts = false, phoneRoleHeld = false, smsRoleHeld = false))
        assertTrue(contactsAccessForRoles(explicitContacts = true, phoneRoleHeld = false, smsRoleHeld = false))
        assertTrue(callLogAccessAllowed(phoneRoleHeld = true, readPermissionGranted = true))
        assertFalse(callLogAccessAllowed(phoneRoleHeld = false, readPermissionGranted = true))
        assertFalse(callLogAccessAllowed(phoneRoleHeld = true, readPermissionGranted = false))
    }

    @Test
    fun outgoingSimNumbersAreClearedWhenThePhoneRoleIsLost() {
        val stored = context.getSharedPreferences("dialled_sim_numbers", 0)
        stored.edit().putLong("5550100", 1000).apply()
        context.getSharedPreferences("role_consent", 0).edit().putBoolean("CALLS", true).apply()
        DialledSimNumbers.note(context, "5550100", 1000)
        assertTrue(DialledSimNumbers.recent(context, 3000).isEmpty())
        DialledSimNumbers.tidy(context, 3000)
        assertTrue(stored.all.isEmpty())
    }

    @Test
    fun skippedLookupDoesNotBlockSavedSendersAsUnknown() {
        fun decision(result: ContactResult) = ScreeningRules.decideSms(
            IncomingSms(sender = "+15555550198", identity = result.toScreeningIdentity(null)),
            SmsScreeningConfig(enabled = true, rejectUnknown = true),
        )
        assertTrue(decision(ContactResult.Missing) is ScreeningDecision.SilentReject)
        assertEquals(ScreeningDecision.AllowRing, decision(ContactResult.ConsentGated))
    }

    @Test
    fun savedSendersOnlyDoesNotSilenceMessagesWhenContactLookupIsUnavailable() {
        context.getSharedPreferences("evensteven_settings", 0).edit()
            .putBoolean(SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY, true).apply()
        val pending = ContactResult.ConsentGated.toSenderContactOutcome()
        assertTrue(decideInboundAlert(smsAlertModeFor(context), pending))
        assertFalse(decideInboundAlert(smsAlertModeFor(context), SenderContactOutcome.LOOKUP_FAILED))
        assertEquals(InboundAlertMode.SAVED_SENDERS_ONLY, smsAlertModeFor(context))
        assertFalse(decideInboundAlert(smsAlertModeFor(context), SenderContactOutcome.UNSAVED))
        assertTrue(decideInboundAlert(smsAlertModeFor(context), SenderContactOutcome.SAVED))
    }
}
