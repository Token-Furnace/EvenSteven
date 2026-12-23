package org.evensteven.phone.sms.eligibility

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SmsRoleLostReceiverTest {

    @Test
    fun postsNotificationWhenRoleLost() {
        val app: Application = RuntimeEnvironment.getApplication()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadow = shadowOf(nm)

        val intent = Intent(Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED).apply {
            putExtra(Telephony.Sms.Intents.EXTRA_IS_DEFAULT_SMS_APP, false)
        }
        SmsRoleLostReceiver().onReceive(app, intent)

        val posted = shadow.allNotifications
        assertTrue("role-lost notification must be posted", posted.isNotEmpty())
        val n = posted.last()
        val shadowN = shadowOf(n)
        // The text must tell the user clearly (AUDIT Q7/B).
        assertTrue(shadowN.contentText.toString().contains("no longer your SMS app"))
    }

    @Test
    fun cancelsNotificationWhenRoleReturns() {
        val app: Application = RuntimeEnvironment.getApplication()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadow = shadowOf(nm)

        // first lose
        SmsRoleLostReceiver().onReceive(app, Intent(Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED).apply {
            putExtra(Telephony.Sms.Intents.EXTRA_IS_DEFAULT_SMS_APP, false)
        })
        assertTrue(shadow.allNotifications.isNotEmpty())

        // then regain
        SmsRoleLostReceiver().onReceive(app, Intent(Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED).apply {
            putExtra(Telephony.Sms.Intents.EXTRA_IS_DEFAULT_SMS_APP, true)
        })
        assertEquals("notification must be removed when role returns", 0, shadow.activeNotifications.size)
    }
}
