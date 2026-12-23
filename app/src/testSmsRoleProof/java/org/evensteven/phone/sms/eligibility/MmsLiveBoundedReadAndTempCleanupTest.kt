package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D3 source pins (Refs #42 #450): MmsLive must not do unbounded reads of the
 * provider picture answer or the downloaded MMS temp file, and every temp
 * file created in MmsLive must be deleted on every failure exit (success
 * exits that hand the file to a pending result intent keep the file; the
 * result receiver's finally deletes it then).
 *
 * Source pins because the Android receiver/ContentResolver sites have no
 * host-JVM harness in this source set (precedent:
 * [EligibilityFailureLoggingTest]). The bounded-read half is
 * behaviour-tested in [MmsWireTest] against [MmsWire.readBounded].
 */
class MmsLiveBoundedReadAndTempCleanupTest {

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    private val mmsLive: String = readSource("MmsLive.kt")

    @Test
    fun noUnboundedReadBytesInMmsLive() {
        assertFalse(
            "MmsLive must not use unbounded readBytes() on the picture stream or the temp PDU file",
            mmsLive.contains(".readBytes()"),
        )
    }

    @Test
    fun shrinkReadsBoundedAndReceivedReadsBounded() {
        val shrink = mmsLive
            .substringAfter("private fun shrink(")
            .substringBefore("fun arrived(")
        assertTrue(
            "shrink() must read the picture stream through the bounded helper",
            shrink.contains("readBounded"),
        )
        assertTrue(
            "a source of any size is decoded from the stream: bounds first, then sampled, never held whole in memory",
            shrink.contains("inJustDecodeBounds") && shrink.contains("MmsRules.sampleSize(") &&
                shrink.contains("decodeStream") && !shrink.contains("decodeByteArray"),
        )
        assertTrue(
            "the byte-identical fast path must stop reading at the output cap",
            shrink.contains("readBounded(it, cap)"),
        )
        val fetched = mmsLive
            .substringAfter("\"org.evensteven.phone.MMS_FETCHED\" ->")
        assertTrue(
            "MMS_FETCHED must read the temp PDU through the bounded helper at the carrier answer cap",
            fetched.contains("readBounded") && fetched.contains("MAX_RECEIVED_BYTES"),
        )
        assertTrue(
            "oversized/unparseable received PDU keeps the unparsed category with the file length",
            fetched.contains("category=unparsed") && fetched.contains("bytes=") && fetched.contains("f.length()"),
        )
    }

    @Test
    fun fetchDeletesTempOnNoManagerAndThrowExits() {
        val fetch = mmsLive
            .substringAfter("private fun fetch(")
            .substringBefore("private fun addresses(")
        val deletes = "f.delete()".toRegex().findAll(fetch).count()
        assertTrue(
            "fetch() must delete its temp file on the no_manager exit and on the send-failure exit (was: 0 deletes, both leaked)",
            deletes >= 2,
        )
    }

    @Test
    fun sendDeletesTempWhenWriteThrowsBeforeRunCatching() {
        val transmit = mmsLive
            .substringAfter("private fun transmit(")
            .substringBefore("fun resend(")
        val guarded = transmit.substringAfter("runCatching {").substringBefore("}.getOrElse")
        assertTrue(
            "writing the PDU and handing it over must share one guard, so either failure deletes the temp file",
            guarded.contains("f.writeBytes(") && guarded.contains("sendMultimediaMessage("),
        )
        assertTrue(
            "the guard must delete the temp file and leave the row FAILED",
            transmit.substringAfter("}.getOrElse").let { it.contains("f.delete()") && it.contains("MESSAGE_BOX_FAILED") },
        )
    }

    @Test
    fun ackTempDeletedOnThrowAndNoManagerButKeptOnSuccess() {
        val ack = mmsLive.substringAfter("val a = file(c)")
        val deletes = "a.delete()".toRegex().findAll(ack).count()
        assertTrue(
            "ACK temp 'a' must be deleted when writeBytes/pending/send throws or no manager exists (was: 0 deletes); on success the ACKED result finally owns it",
            deletes >= 2,
        )
        assertTrue(
            "result() finally must still delete the receiver's own temp file f on every branch",
            mmsLive.contains("finally") && mmsLive.contains("f.delete()"),
        )
    }
}
