package org.evensteven.phone.sms.eligibility

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SmsRejectedReceiverTest {
    @Test
    fun alertsUserOnSmsRejectedWhenRoleHeld() {
        val app: Application = RuntimeEnvironment.getApplication()
        shadowOf(app).setDefaultSmsPackage(app.packageName)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadow = shadowOf(nm)

        SmsRejectedReceiver().onReceive(app, Intent(Telephony.Sms.Intents.SMS_REJECTED_ACTION))

        assertTrue("user must be alerted when an SMS is rejected", shadow.allNotifications.isNotEmpty())
    }

    @Test
    fun noAlertWhenRoleNotHeld() {
        val app: Application = RuntimeEnvironment.getApplication()
        shadowOf(app).setDefaultSmsPackage("com.other.sms")
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadow = shadowOf(nm)

        SmsRejectedReceiver().onReceive(app, Intent(Telephony.Sms.Intents.SMS_REJECTED_ACTION))

        assertTrue(shadow.allNotifications.isEmpty())
    }
}
