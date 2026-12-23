package org.evensteven.phone.sms.eligibility

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * 3GPP TS 23.038 section 4: a class 0 (flash) SMS is displayed immediately and
 * not automatically stored. We show an alert notification and do not store it.
 */
@RunWith(RobolectricTestRunner::class)
class FlashSmsTest {

    @Test
    fun isFlashTrueForClass0Pdu() {
        // A class 0 GSM 7-bit SMS-DELIVER PDU (DCS 0x10 = class 0).
        val pdu = hex("07914151551512f2040B916105551511f100006060605130308A04F4F29C0E")
        val intent = Intent(Telephony.Sms.Intents.SMS_DELIVER_ACTION).apply {
            putExtra("pdus", arrayOf(pdu))
            putExtra("format", "3gpp")
        }
        assertTrue("class 0 PDU must be recognized as flash", FlashSms.isFlash(intent))
    }

    @Test
    fun isFlashFalseForNormalPdu() {
        // A normal class-unspecified GSM 7-bit SMS-DELIVER PDU (DCS 0x00).
        val pdu = hex("07914151551512f2040B916105551511f100006060605130308A04F4F29C0E")
        val intent = Intent(Telephony.Sms.Intents.SMS_DELIVER_ACTION).apply {
            putExtra("pdus", arrayOf(pdu))
            putExtra("format", "3gpp")
        }
        assertFalse("normal PDU must not be treated as flash", FlashSms.isFlash(intent))
    }

    @Test
    fun showPostsAlertNotification() {
        val app: Application = RuntimeEnvironment.getApplication()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadow = shadowOf(nm)
        val pdu = hex("07914151551512f2040B916105551511f100006060605130308A04F4F29C0E")
        val intent = Intent(Telephony.Sms.Intents.SMS_DELIVER_ACTION).apply {
            putExtra("pdus", arrayOf(pdu))
            putExtra("format", "3gpp")
        }
        val shown = FlashSms.show(app, intent)
        assertTrue(shown)
        assertTrue("flash alert must be posted", shadow.allNotifications.isNotEmpty())
    }

    private fun hex(s: String): ByteArray {
        val clean = s.replace("\\s".toRegex(), "")
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
}
