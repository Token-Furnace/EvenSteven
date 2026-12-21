package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4 no-silent-text-failure pins for the proof-flavor [AndroidSmsSender]
 * (proposed tests 7 and 8 in the lead hunt, suspects S16/S17):
 *
 *  - S16: a DELIVERED broadcast with a non-RESULT_OK code (the carrier
 *    reports delivery failed) was silently dropped: no failure category,
 *    no log, and the part read as SENT awaiting delivery forever.
 *  - S17: a multipart part that was never registered for a modem hand-off
 *    (no entry, because part 0 never ran) returned `Uncertain`, recording
 *    "may have been sent" for a part this sender definitively never sent.
 *
 * Source pins (repo precedent: EngineSwitchSynchronizationTest) because
 * the sender/receiver needs Android radio state and this source set has
 * no device harness; the pure mapping helpers remain pinned in
 * [AndroidSmsSenderTest].
 */
class AndroidSmsSenderFailureLoggingTest {

    private val source: String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/AndroidSmsSender.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/AndroidSmsSender.kt"),
        File("src/main/java/org/evensteven/phone/sms/AndroidSmsSender.kt"),
        File("app/src/main/java/org/evensteven/phone/sms/AndroidSmsSender.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun deliveryReportFailureIsRecordedNotDropped() {
        val start = source.indexOf("PartReport.NOT_DELIVERED ->")
        assertTrue("missing NOT_DELIVERED branch", start >= 0)
        val end = source.indexOf("override fun send(", start)
        assertTrue("missing send() after the receiver", end > start)
        val branch = source.substring(start, end)
        assertTrue(
            "a non-OK DELIVERED report must record the delivery_failed category instead of being silently dropped",
            branch.contains("category=delivery_failed")
        )
        assertTrue(
            "the delivery_failed category must go through the injected log channel",
            branch.contains("log(")
        )
    }

    @Test
    fun unsentLaterPartsAreNotAmbiguousUnknown() {
        val start = source.indexOf("private fun sendAsMultipart(")
        assertTrue("missing sendAsMultipart", start >= 0)
        val end = source.indexOf("fun close()", start)
        assertTrue("missing close() after sendAsMultipart", end > start)
        val window = source.substring(start, end)
        assertTrue(
            "a multipart part with no registered entry was never handed to the modem and must record Failed, not Uncertain",
            window.contains("multipartEntries[key] ?: return SmsSendResult.Failed")
        )
    }
}
