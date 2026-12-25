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
        File("src/main/java/org/evensteven/phone/sms/$relative"),
        File("app/src/main/java/org/evensteven/phone/sms/$relative"),
        File("src/main/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/main/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun providerWorkStopsWhenRoleLostButLiveSenderStillRouted() {
        val src = readSource("SmsReportLedger.kt")
        val receiver = src.substringAfter("class SmsReportReceiver")
        val routed = receiver.indexOf("routeToLiveSender(part, report)")
        val async = receiver.indexOf("goAsync()", routed)
        assertTrue("report must still reach the live sender", routed >= 0)
        assertTrue("provider work goes async after routing", async > routed)
        val writeRowStart = src.indexOf("private fun writeRow(c: Context")
        val gate = src.indexOf("isSmsRoleHeld()", writeRowStart)
        val update = src.indexOf("contentResolver.update", writeRowStart)
        assertTrue("writeRow must be role-gated before the update", writeRowStart >= 0 && gate > writeRowStart && update > gate)
    }
}
