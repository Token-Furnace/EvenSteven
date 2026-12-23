package org.evensteven.phone.sms.eligibility

import android.app.Application
import android.content.Context
import android.provider.Telephony
import org.evensteven.phone.sms.ProofCarrierSmsHistorySupport
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSmsManager

/**
 * AUDIT Q7 (A): provider access / observation stops when the SMS role is lost.
 */
@RunWith(RobolectricTestRunner::class)
class SmsRoleGateAccessTest {

    @Test
    fun startObservingDoesNotRegisterWhenRoleNotHeld() {
        val app: Application = RuntimeEnvironment.getApplication()
        // Role not held: default SMS package is not us.
        shadowOf(app).setDefaultSmsPackage("com.other.sms")
        val resolver = app.contentResolver
        val before = shadowOf(resolver).contentObservers.size

        val handle = ProofCarrierSmsHistorySupport().startObserving(app) { }
        val after = shadowOf(resolver).contentObservers.size

        assertEquals("no provider observer must be registered without the SMS role", before, after)
        handle.close() // no-op
    }

    @Test
    fun startObservingRegistersWhenRoleHeld() {
        val app: Application = RuntimeEnvironment.getApplication()
        shadowOf(app).setDefaultSmsPackage(app.packageName)
        val resolver = app.contentResolver
        val before = shadowOf(resolver).contentObservers.size

        val handle = ProofCarrierSmsHistorySupport().startObserving(app) { }
        val after = shadowOf(resolver).contentObservers.size

        assertTrue("observer should be registered when role is held", after > before)
        handle.close()
    }
}
