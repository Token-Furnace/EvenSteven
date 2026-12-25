package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AUDIT Q7: SmsReportReceiver must not touch the provider when the SMS role
 * is lost, while the in-memory sender still receives the report so a waiting
 * send can finish. Plain wiring pins (no Robolectric in this repo;
 * precedent [SmsRefusedNoticeWiringTest]): the ordering below is the
 * contract — route in memory first, then stop before any provider work.
 */
class SmsReportReceiverRoleGateTest {

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/$relative"),
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun providerWorkStopsWhenRoleLostButLiveSenderStillRouted() {
        val src = readSource("SmsReportLedger.kt")
        val receiver = src.substringAfter("class SmsReportReceiver")
        val routed = receiver.indexOf("routeToLiveSender(part, report)")
        val stop = receiver.indexOf("if (!roleHeld) return")
        val async = receiver.indexOf("goAsync()", stop)
        assertTrue("report must still reach the live sender", routed >= 0)
        assertTrue("provider work must stop when the role is lost", stop > routed)
        assertTrue("no async provider work may start after the stop", async > stop)
        // The row write helper is gated the same way, before its provider update.
        val writeRowStart = src.indexOf("private fun writeRow(c: Context")
        val gate = src.indexOf("isSmsRoleHeld()", writeRowStart)
        val update = src.indexOf("contentResolver.update", writeRowStart)
        assertTrue("writeRow must be role-gated before the update", writeRowStart >= 0 && gate > writeRowStart && update > gate)
    }
}
