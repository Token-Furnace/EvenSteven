package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1151 source pins for the provider side of [MmsLive] (no host-JVM
 * harness, precedent [MmsLiveWiringTest]): an over-limit picked video is
 * refused before any row or PDU exists, a retried video is re-checked before
 * the PDU leaves, and a received video part is the row's display part while
 * the text/plain caption stays.
 */
class MmsLiveVideoSeamPinsTest {

    private fun source(relative: String): String = listOf(File("src/$relative"), File("app/src/$relative"))
        .first { it.exists() }.readText()

    private val live = source("smsRoleProof/java/org/evensteven/phone/sms/eligibility/MmsLive.kt")

    @Test
    fun overLimitVideoIsRefusedBeforeAnyRowOrPdu() {
        val send = live.substringAfter("fun send(c: Context").substringBefore("private fun newTid()")
        val refuse = send.indexOf("category=video_too_large")
        assertTrue("over-limit video must log its refusal", refuse >= 0)
        assertTrue("refused before the outbox row exists", refuse < send.indexOf("MESSAGE_BOX_OUTBOX"))
        assertTrue("refused before the PDU is handed over", refuse < send.indexOf("transmit(c,"))
    }

    @Test
    fun videoWithinRoomReachesTheWireAsItsOwnPart() {
        val send = live.substringAfter("fun send(c: Context").substringBefore("private fun newTid()")
        assertTrue("byte-identical video read bounded by the room", send.contains("readBounded(it, room)"))
        assertTrue("video part keeps the picked content type", send.contains("Shrunk(bytes, declared)"))
    }

    @Test
    fun resendRebuildsAVideoPartAndRechecksTheLimitBeforeThePdu() {
        val resend = live.substringAfter("fun resend(").substringBefore("private fun settleAbandoned(")
        assertTrue("resend reads a stored video part", resend.contains("startsWith(\"video/\")"))
        val transmit = live.substringAfter("private fun transmit(").substringBefore("fun resend(")
        val recheck = transmit.indexOf("category=video_too_large")
        assertTrue("retried video rechecked against today's cap", recheck >= 0)
        assertTrue("recheck before the PDU is written", recheck < transmit.indexOf("writeBytes("))
    }

    @Test
    fun receivedVideoPartIsTheDisplayPartAndCaptionStays() {
        val rows = live.substringAfter("fun rows(")
        assertTrue("video part picked for display", rows.contains("videoPic == 0L"))
        assertTrue("video part used when no picture part", rows.contains("if (pic != 0L) pic else videoPic"))
        assertTrue("text/plain caption still concatenated", rows.contains("t == \"text/plain\""))
    }
}
