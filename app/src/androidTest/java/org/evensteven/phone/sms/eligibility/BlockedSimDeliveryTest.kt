package org.evensteven.phone.sms.eligibility

import android.provider.Telephony
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.data.smsScreeningConfig
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.smsinbound.AssembledMessage
import org.evensteven.smsinbound.MessageKey
import org.evensteven.smsprovider.ContactResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BlockedSimDeliveryTest {
    @Test
    fun disabledScreeningStoresBlockedSimTextsAndDeliversWhenBlockedStoreFails() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("Requires SMS role", AndroidSmsRoleGate(context).isSmsRoleHeld())
        val settings = EvenStevenApp.instance.settingsRepository
        assertFalse("Requires ordinary callback state", settings.isAfterEmergencyCall())
        val call = settings.current.screeningConfig
        val sms = settings.current.smsScreeningConfig
        val sender = "+12045550199"
        val marker = UUID.randomUUID().toString()
        val blockedBodies = listOf("$marker-blocked-1", "$marker-blocked-2")
        val ordinaryBodies = listOf("$marker-ordinary-1", "$marker-ordinary-2")
        val fault = "$marker-fault"
        val resolver = context.contentResolver
        fun deliver(from: String, body: String, ref: Int): List<String> {
            val lines = mutableListOf<String>()
            val receipt = IntakeOutcome.Complete(
                message = AssembledMessage(
                    key = MessageKey(1, from, ref), body = body, partCount = 1,
                    completedAt = System.currentTimeMillis(),
                ),
                contact = ContactResult.Found, wireIdentity = body, alertAllowed = true,
            )
            deliverOnAndroid(context, receipt, log = { lines.add(it) })
            return lines
        }
        fun countInInbox(body: String): Int =
            requireNotNull(resolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf("_id"), "body = ?", arrayOf(body), null)).use { it.count }

        try {
            settings.setScreeningConfig(call.copy(enabled = false, explicitDeny = setOf(sender)))
            settings.setSmsScreeningConfig(sms.copy(enabled = false))
            blockedBodies.forEachIndexed { i, body ->
                val log = deliver(sender, body, i)
                assertTrue(log.any { it == "SMS_SCREENED category=blocked reason=EXPLICIT_DENY" })
                assertEquals(0, countInInbox(body))
            }
            AndroidSmsProofDatabase(context).use { helper ->
                val db = helper.writableDatabase
                for (body in blockedBodies) {
                    db.rawQuery("SELECT unread FROM blocked_sms WHERE body = ?", arrayOf(body)).use {
                        assertEquals(1, it.count)
                        assertTrue(it.moveToFirst())
                        assertEquals(0, it.getInt(0))
                    }
                }
                db.execSQL("CREATE TRIGGER fail_blocked_1671 BEFORE INSERT ON blocked_sms WHEN NEW.body = '$fault' BEGIN SELECT RAISE(ABORT,'injected'); END")
                try {
                    val log = deliver(sender, fault, 3)
                    assertTrue(log.any { it.startsWith("DELIVERY_EXCEPTION category=blocked_store ") })
                    assertEquals(1, countInInbox(fault))
                } finally {
                    db.execSQL("DROP TRIGGER fail_blocked_1671")
                }
            }
            ordinaryBodies.forEachIndexed { i, body ->
                deliver("+12045550198", body, i)
                assertEquals(1, countInInbox(body))
            }
        } finally {
            settings.setScreeningConfig(call)
            settings.setSmsScreeningConfig(sms)
            resolver.delete(Telephony.Sms.CONTENT_URI, "body LIKE ?", arrayOf("$marker%"))
            AndroidSmsProofDatabase(context).use { helper ->
                helper.writableDatabase.delete("blocked_sms", "body LIKE ?", arrayOf("$marker%"))
                helper.writableDatabase.delete("sms_audit", "message_id LIKE ?", arrayOf("$marker%"))
            }
        }
    }
}
