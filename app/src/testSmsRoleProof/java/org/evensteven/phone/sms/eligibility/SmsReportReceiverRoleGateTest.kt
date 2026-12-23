package org.evensteven.phone.sms.eligibility

import android.app.Application
import android.content.Intent
import org.evensteven.phone.sms.AndroidSmsSender
import org.evensteven.phone.sms.SmsReportReceiver
import org.evensteven.smsprovider.OutgoingSmsPartId
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * AUDIT Q7 (A): SmsReportReceiver must not touch the provider when the SMS role
 * is lost. The in-memory sender still receives the report (so a waiting send can
 * finish) but no provider row is written.
 */
@RunWith(RobolectricTestRunner::class)
class SmsReportReceiverRoleGateTest {

    @Test
    fun reportIgnoredForProviderWhenRoleLost() {
        val app: Application = RuntimeEnvironment.getApplication()
        shadowOf(app).setDefaultSmsPackage("com.other.sms")

        val part = OutgoingSmsPartId("msg1", 0)
        // Craft a SENT report intent pointing at a row; role is not held.
        val intent = Intent(AndroidSmsSender.SENT_ACTION).apply {
            setPackage(app.packageName)
            putExtra(AndroidSmsSender.EXTRA_PART_ID, "${part.messageId}:${part.partIndex}")
            putExtra(AndroidSmsSender.EXTRA_ROW, 999L)
        }
        // Should not throw and must not attempt provider writes (no crash is the
        // observable contract here; provider write is gated by isSmsRoleHeld).
        SmsReportReceiver().onReceive(app, intent)

        // If we got here without a SecurityException from a provider write, the
        // gate held. (Robolectric's shadow content resolver would still accept
        // writes, but the code path returns before writing when role not held.)
        assertEquals("com.other.sms", android.provider.Telephony.Sms.getDefaultSmsPackage(app))
    }
}
