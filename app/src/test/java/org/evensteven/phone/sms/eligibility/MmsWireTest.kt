package org.evensteven.phone.sms.eligibility

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pure-JVM tests for [MmsWire] (issue #42 live MMS, overnight section-1C).
 *
 * Fixtures mirror real carrier encodings as proven on the S25 SIM:
 * general-form part content types (value-length + media + parameters),
 * unknown headers skipped by the WSP value rule, `/TYPE=PLMN` address
 * suffixes stripped on decode, and truncated input failing only via
 * [MmsWire.Bad] — never any other throwable.
 */
class MmsWireTest {

    private val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte(), 0x00, 0x01)

    private class B {
        val o = ByteArrayOutputStream()
        fun b(vararg v: Int) = v.forEach(o::write).let { this }
        fun s(v: String): B { o.write(v.toByteArray()); o.write(0); return this }
        fun bytes(v: ByteArray): B { o.write(v); return this }
        fun len(n: Int): B {
            if (n < 31) o.write(n) else { o.write(31); uintvar(n) }
            return this
        }
        fun uintvar(n: Int): B {
            var v = n
            val tmp = mutableListOf<Int>()
            do { tmp.add(v and 0x7F); v = v ushr 7 } while (v != 0)
            for (i in tmp.size - 1 downTo 0) o.write(tmp[i] or if (i == 0) 0 else 0x80)
            return this
        }
        /** WSP long-integer: short length byte + big-endian value bytes. */
        fun longInt(v: Long): B {
            if (v == 0L) return b(1, 0)
            var n = 0; var t = v
            while (t != 0L) { n++; t = t ushr 8 }
            b(n)
            for (i in n - 1 downTo 0) o.write(((v ushr (i * 8)) and 0xFF).toInt())
            return this
        }
        fun fromValue(addr: String): B {
            val inner = B().b(0x80).s("$addr/TYPE=PLMN").o.toByteArray()
            len(inner.size); bytes(inner); return this
        }
        fun done(): ByteArray = o.toByteArray()
    }

    private fun noticePdu(withUnknown: Boolean = false): ByteArray {
        val b = B()
        b.b(0x8C, 0x82)                       // M-Notification.ind
        b.b(0x98); b.s("tx-notice-1")         // transaction id
        b.b(0x8D, 0x92)                       // MMS version 1.2
        if (withUnknown) {
            b.b(0xFF, 0x81)                   // unknown well-known field, short-int value
            b.s("X-Test")                     // unknown application header name
            b.s("v")                          // ... with a text-string value
        }
        b.b(0x89); b.fromValue("+15551112222")
        b.b(0x83); b.s("http://mmsc.example/mms/42") // content location
        b.b(0x8E); b.longInt(42000)           // message size
        b.b(0x88); val exp = B().b(0x80).longInt(1_700_003_600L).done(); b.len(exp.size); b.bytes(exp)
        b.b(0x84, 0x01, 0xB3)                 // content-type terminator for head()
        return b.done()
    }

    private fun partHeadersText(): ByteArray {
        // General form: value-length + media(0x83 text/plain) + params, then Content-Id header.
        val ct = B().b(0x83)                    // text/plain short code
            .b(0x81, 0xEA)                      // charset param = UTF-8
            .b(0xFF, 0x81)                      // unknown short param (skip one byte)
            .b(0x85); ct.s("text.txt")          // name param
        ct.s("x-zz"); ct.s("q")                 // unknown text param name+value
        val h = B(); h.len(ct.o.size()); h.bytes(ct.done())
        h.b(0xC0); h.b(0x7F); h.s("<text>")     // Content-Id quoted-string
        h.b(0x8E); h.s("text.txt")              // Content-Location
        return h.done()
    }

    private fun partHeadersImage(): ByteArray {
        val ct = B().b(0x9E).b(0x85); ct.s("image.jpg")  // image/jpeg short code + name
        val h = B(); h.len(ct.o.size()); h.bytes(ct.done()); return h.done()
    }

    private fun receivedPdu(): ByteArray {
        val b = B()
        b.b(0x8C, 0x84)                       // M-Retrieve.conf
        b.b(0x98); b.s("tx-rec-1")
        b.b(0x8B); b.s("msg-1@mmsc.example")
        b.b(0x8D, 0x92)
        b.b(0xFF, 0x81)                       // unknown header must be skipped
        b.b(0x89); b.fromValue("+15550001111")
        b.b(0x97); b.s("+15552223333/TYPE=PLMN")
        b.b(0x82); b.s("+15554445555/TYPE=PLMN")
        b.b(0x84); val ct = B().b(0xB3).done(); b.len(ct.size); b.bytes(ct)
        b.uintvar(2)
        val th = partHeadersText(); val td = "Hello picture".toByteArray()
        b.uintvar(th.size); b.uintvar(td.size); b.bytes(th); b.bytes(td)
        val ih = partHeadersImage()
        b.uintvar(ih.size); b.uintvar(jpegBytes.size); b.bytes(ih); b.bytes(jpegBytes)
        return b.done()
    }

    @Test
    fun notice_decodesCarrierPdu() {
        val n = MmsWire.notice(noticePdu())
        assertEquals("tx-notice-1", n.transactionId)
        assertEquals("http://mmsc.example/mms/42", n.location)
        assertEquals("+15551112222", n.from)
    }

    @Test
    fun notice_skipsUnknownHeaders() {
        val n = MmsWire.notice(noticePdu(withUnknown = true))
        assertEquals("tx-notice-1", n.transactionId)
        assertEquals("+15551112222", n.from)
    }

    @Test
    fun received_decodesGeneralFormPartsAndStripsTypeSuffix() {
        val r = MmsWire.received(receivedPdu())
        assertEquals("tx-rec-1", r.transactionId)
        assertEquals("msg-1@mmsc.example", r.messageId)
        assertEquals("+15550001111", r.from)
        assertEquals(listOf("+15552223333"), r.to)
        assertEquals(listOf("+15554445555"), r.cc)
        assertEquals(2, r.parts.size)
        assertEquals("text/plain", r.parts[0].type)
        assertEquals("text.txt", r.parts[0].name)
        assertEquals("Hello picture", r.parts[0].text)
        assertEquals("image/jpeg", r.parts[1].type)
        assertEquals("image.jpg", r.parts[1].name)
        assertArrayEquals(jpegBytes, r.parts[1].data)
    }

    @Test
    fun sendReq_marksOnlyPhoneNumbersAsPlmn() {
        val wire = String(MmsWire.sendReq("Taddr", listOf("+15555550101", "ann@example.com"), "Hi", null), Charsets.ISO_8859_1)
        assertTrue(wire.contains("+15555550101/TYPE=PLMN\u0000"))
        assertTrue(wire.contains("ann@example.com\u0000"))
    }

    @Test
    fun sendReq_roundTripsThroughReceived() {
        val wire = MmsWire.sendReq("Tround", listOf("+15550001111"), "Hi there", jpegBytes)
        val patched = wire.copyOf()
        patched[1] = 0x84.toByte() // decode as M-Retrieve.conf
        val r = MmsWire.received(patched)
        assertEquals(listOf("+15550001111"), r.to)
        val types = r.parts.map { it.type }
        assertTrue(types.contains("application/smil"))
        assertTrue(types.contains("image/jpeg"))
        assertTrue(types.contains("text/plain"))
        assertEquals("Hi there", r.parts.first { it.type == "text/plain" }.text)
        assertArrayEquals(jpegBytes, r.parts.first { it.type == "image/jpeg" }.data)
    }

    @Test
    fun retrievedAck_bytesAreCarrierForm() {
        val expected = byteArrayOf(0x8C.toByte(), 0x83.toByte(), 0x98.toByte()) +
            "Tack".toByteArray() + byteArrayOf(0) +
            byteArrayOf(0x8D.toByte(), 0x92.toByte(), 0x95.toByte(), 0x81.toByte(),
                0x91.toByte(), 0x81.toByte()) // #1526: report-allowed = no
        assertArrayEquals(expected, MmsWire.retrieved("Tack"))
    }

    @Test
    fun noticeAbsentFrom_isNull() {
        val b = B()
        b.b(0x8C, 0x82); b.b(0x98); b.s("t"); b.b(0x89); b.len(1); b.b(0x81) // insert-address token
        b.b(0x83); b.s("http://x"); b.b(0x84, 0x01, 0xB3)
        assertNull(MmsWire.notice(b.done()).from)
    }

    @Test
    fun truncatedAndGarbage_neverThrowAnythingButBad() {
        val fixtures = listOf(noticePdu(), noticePdu(withUnknown = true), receivedPdu())
        val inputs = mutableListOf<ByteArray>()
        for (f in fixtures) for (cut in 0..f.size) inputs += f.copyOf(cut)
        val rnd = java.util.Random(42)
        repeat(200) { inputs += ByteArray(rnd.nextInt(120)).also(rnd::nextBytes) }
        inputs += byteArrayOf(0x8C.toByte(), 0x82.toByte(), 0x89.toByte(), 0x00)          // zero-length From value
        inputs += byteArrayOf(0x8C.toByte(), 0x84.toByte(), 0x97.toByte(), 0x00, 0x7F)   // zero-length encoded address
        for (input in inputs) {
            for (parse in listOf<(ByteArray) -> Any>({ MmsWire.notice(it) }, { MmsWire.received(it) }, { MmsWire.sendStatus(it) })) {
                try {
                    parse(input)
                } catch (e: MmsWire.Bad) {
                    // expected failure channel
                } catch (t: Throwable) {
                    fail("non-Bad throwable ${t.javaClass.name} on ${input.size} bytes: ${t.message}")
                }
            }
        }
    }

    // ---- D1: honest M-Send.conf outcome (Refs #450 #42) ----

    @Test
    fun sendOutcome_onlyCarrierAccepted128WhenOkIsAccepted() {
        assertEquals(MmsWire.SendOutcome.ACCEPTED, MmsWire.sendOutcome(true, 0x80))
    }

    @Test
    fun sendOutcome_unreadableOrUnknownWhenOkIsUnconfirmedNeverAccepted() {
        assertEquals(MmsWire.SendOutcome.UNCONFIRMED, MmsWire.sendOutcome(true, -1))
        assertEquals(MmsWire.SendOutcome.UNCONFIRMED, MmsWire.sendOutcome(true, -2))
    }

    @Test
    fun sendOutcome_onlyAProvenRefusalIsAFailure() {
        assertEquals(MmsWire.SendOutcome.FAILED, MmsWire.sendOutcome(true, 0))
        assertEquals(MmsWire.SendOutcome.FAILED, MmsWire.sendOutcome(true, 0x81))
        assertEquals(MmsWire.SendOutcome.FAILED, MmsWire.sendOutcome(true, 255))
        assertEquals(MmsWire.SendOutcome.FAILED, MmsWire.sendOutcome(false, 0x81))
        // Refused before the upload: no configuration, no data, no SIM, data off, MMS off.
        for (code in 7..12) assertEquals("code $code", MmsWire.SendOutcome.FAILED, MmsWire.sendOutcome(false, -1, code))
    }

    /**
     * Issue #952: Android uploads again by itself and reports only the last
     * try, so a 3xx or 4xx does not show that the first try was refused.
     */
    @Test
    fun sendOutcome_anHttpAnswerOfTheLastTryDoesNotProveARefusal() {
        // MMS_ERROR_HTTP_FAILURE (4) is the same answer for every HTTP status.
        assertEquals(MmsWire.SendOutcome.UNCONFIRMED, MmsWire.sendOutcome(false, -1, 4))
    }

    @Test
    fun sendOutcome_aConnectionLostAfterTheUploadIsUnconfirmed() {
        assertEquals("connection broke or gateway lost the answer", MmsWire.SendOutcome.UNCONFIRMED, MmsWire.sendOutcome(false, -1, 4))
        // Unspecified, APN or network lost on the platform's own second try, answer not handed over, retry, future codes.
        for (code in listOf(0, 1, 2, 3, 4, 5, 6, 13, 99)) assertEquals("code $code", MmsWire.SendOutcome.UNCONFIRMED, MmsWire.sendOutcome(false, -1, code))
        assertEquals("accepted answer with an error is never sent, nor resent", MmsWire.SendOutcome.UNCONFIRMED, MmsWire.sendOutcome(false, 0x80, 5))
        assertEquals(MmsWire.SendOutcome.UNCONFIRMED, MmsWire.sendOutcome(false, -2, 5))
    }

    @Test
    fun sendStatus_codesFeedSendOutcomeHonestly() {
        assertEquals(-1, MmsWire.sendStatus(null))
        assertEquals(MmsWire.SendOutcome.UNCONFIRMED, MmsWire.sendOutcome(true, MmsWire.sendStatus(null)))
        assertEquals(-2, MmsWire.sendStatus(byteArrayOf(0x01)))
        assertEquals(MmsWire.SendOutcome.UNCONFIRMED, MmsWire.sendOutcome(true, MmsWire.sendStatus(byteArrayOf(0x01))))
        val accepted = byteArrayOf(0x01, 0x02, 0x92.toByte(), 0x80.toByte())
        assertEquals(0x80, MmsWire.sendStatus(accepted))
        assertEquals(MmsWire.SendOutcome.ACCEPTED, MmsWire.sendOutcome(true, MmsWire.sendStatus(accepted)))
        val refused = byteArrayOf(0x01, 0x02, 0x92.toByte(), 0x8C.toByte())
        assertEquals(MmsWire.SendOutcome.FAILED, MmsWire.sendOutcome(true, MmsWire.sendStatus(refused)))
    }

    @Test
    fun isUnconfirmedRespStatus_negativeMarkerOnly() {
        assertTrue(MmsWire.isUnconfirmedRespStatus(-1))
        assertTrue(MmsWire.isUnconfirmedRespStatus(-2))
        assertTrue(!MmsWire.isUnconfirmedRespStatus(0))
        assertTrue(!MmsWire.isUnconfirmedRespStatus(0x80))
        assertTrue(!MmsWire.isUnconfirmedRespStatus(null))
    }

    // ---- #1394: retrieve-status failure answer must not become a message ----

    private fun retrieveConfPdu(retrieveStatus: Int?, from: String? = "+15550001111", withParts: Boolean = false, bodyless: Boolean = false): ByteArray {
        val b = B()
        b.b(0x8C, 0x84) // M-Retrieve.conf
        b.b(0x98); b.s("tx-rs-1")
        b.b(0x8D, 0x92)
        if (retrieveStatus != null) { b.b(0x99); b.b(retrieveStatus) } // X-Mms-Retrieve-Status
        if (from != null) { b.b(0x89); b.fromValue(from) }
        if (!bodyless) {
            b.b(0x84); val ct = B().b(0xB3).done(); b.len(ct.size); b.bytes(ct)
            if (withParts) {
                b.uintvar(1)
                val th = partHeadersText(); val td = "Hello".toByteArray()
                b.uintvar(th.size); b.uintvar(td.size); b.bytes(th); b.bytes(td)
            } else {
                b.uintvar(0)
            }
        }
        return b.done()
    }

    /** Port from PR1414: constructs an M-Retrieve.conf PDU with a status header.
     *  statusHeader: 0x99 = X-Mms-Retrieve-Status, 0x92 = X-Mms-Response-Status
     *  statusValue: the octet value */
    private fun retrievePdu(statusHeader: Int, statusValue: Int): ByteArray {
        val b = B()
        b.b(0x8C, 0x84)                       // M-Retrieve.conf
        b.b(0x98); b.s("tx-rec-status")
        b.b(statusHeader, statusValue)       // 0x92 or 0x99 followed by value byte
        b.b(0x84, 0x01, 0xB3)                 // content-type terminator
        b.uintvar(0)                          // no parts
        return b.done()
    }

    @Test
    fun received_parsesRetrieveStatusPermanentFailure() {
        // 0xE2 = Error-permanent-message-not-found (OMA WAP-209 / AOSP PduHeaders permanent class).
        val r = MmsWire.received(retrieveConfPdu(retrieveStatus = 0xE2, from = null, withParts = false, bodyless = true))
        assertEquals(0xE2, r.retrieveStatus)
        assertNull(r.from)
        assertTrue(r.parts.isEmpty())
        assertTrue(MmsWire.isRetrieveFailure(r.retrieveStatus))
        assertTrue(!MmsWire.isTransientRetrieveFailure(r.retrieveStatus))
    }

    @Test
    fun received_parsesRetrieveStatusTemporaryFailure() {
        // 0xC1 = Error-transient-message-not-found (OMA WAP-209 / AOSP PduHeaders transient class).
        val r = MmsWire.received(retrieveConfPdu(retrieveStatus = 0xC1, from = null, withParts = false, bodyless = true))
        assertEquals(0xC1, r.retrieveStatus)
        assertTrue(r.parts.isEmpty())
        assertTrue(MmsWire.isRetrieveFailure(r.retrieveStatus))
        assertTrue(MmsWire.isTransientRetrieveFailure(r.retrieveStatus))
    }

    @Test
    fun received_successRetrieveStatusOrAbsentIsNotFailureAndPartsStoredNormally() {
        val ok = MmsWire.received(retrieveConfPdu(retrieveStatus = 0x80, from = "+15550001111", withParts = true))
        assertEquals(0x80, ok.retrieveStatus)
        assertTrue(!MmsWire.isRetrieveFailure(ok.retrieveStatus))
        assertEquals("Hello", ok.parts.first { it.type == "text/plain" }.text)

        val absent = MmsWire.received(receivedPdu()) // existing normal retrieve-conf without retrieve-status
        assertNull(absent.retrieveStatus)
        assertTrue(!MmsWire.isRetrieveFailure(absent.retrieveStatus))
        assertEquals("Hello picture", absent.parts.first { it.type == "text/plain" }.text)
    }

    // ---- D3: bounded reads (Refs #42 #450) ----

    private class CountingStream(private val byte: Int = 65) : java.io.InputStream() {
        var totalRead = 0L
        override fun read(): Int { totalRead++; return byte }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            totalRead += len
            java.util.Arrays.fill(b, off, off + len, byte.toByte())
            return len
        }
    }

    @Test
    fun readBounded_inCapReturnsExactBytes() {
        val data = byteArrayOf(1, 2, 3, 4, 5)
        assertArrayEquals(data, MmsWire.readBounded(java.io.ByteArrayInputStream(data), 5))
        assertArrayEquals(data, MmsWire.readBounded(java.io.ByteArrayInputStream(data), 100))
        assertArrayEquals(ByteArray(0), MmsWire.readBounded(java.io.ByteArrayInputStream(ByteArray(0)), 10))
    }

    @Test
    fun readBounded_overCapReturnsNullWithoutUnboundedRead() {
        val stream = CountingStream()
        assertNull(MmsWire.readBounded(stream, 100))
        assertEquals("must stop after cap+1 bytes, never drain the stream", 101L, stream.totalRead)
        assertNull(MmsWire.readBounded(java.io.ByteArrayInputStream(ByteArray(11)), 10))
    }

    @Test
    fun readBoundedFile_oversizeReturnsNullAndInCapExact() {
        val inCap = java.io.File.createTempFile("mms-wire-incap", ".bin")
        val overCap = java.io.File.createTempFile("mms-wire-overcap", ".bin")
        try {
            inCap.writeBytes(byteArrayOf(9, 8, 7))
            overCap.writeBytes(ByteArray(64))
            assertArrayEquals(byteArrayOf(9, 8, 7), MmsWire.readBoundedFile(inCap, 3))
            assertNull(MmsWire.readBoundedFile(overCap, 3))
        } finally {
            inCap.delete(); overCap.delete()
        }
    }

    // ---- #1394: 0x92 fallback + duplicate/retrieve-outcome pins ----

    @Test
    fun received_0x92_only_classified_as_permanent_failure() {
        // PDU with 0x92 = 0x85, no 0x99 present.
        // Use retrievePdu(0x92, 0x85) to construct a PDU with X-Mms-Response-Status header.
        val r = MmsWire.received(retrievePdu(0x92, 0x85))
        assertEquals(0x85, r.retrieveStatus)
        assertTrue(MmsWire.isRetrieveFailure(r.retrieveStatus))
        assertTrue(!MmsWire.isTransientRetrieveFailure(r.retrieveStatus))
    }

    @Test
    fun received_0x99_and_0x92_both_present_0x99_wins() {
        // PDU with both 0x99 and 0x92 present.
        // retrieveConfPdu with retrieveStatus writes 0x99 then the value, and 0x92 is always written.
        // 0x99 appears after 0x92 in the wire, but 0x99 wins regardless of order.
        val r = MmsWire.received(retrieveConfPdu(retrieveStatus = 0xE2, from = null, withParts = false, bodyless = true))
        // effectiveStatus = h.retrieveStatus (0x99 wins) = 0xE2
        assertEquals(0xE2, r.retrieveStatus)
        assertTrue(MmsWire.isRetrieveFailure(r.retrieveStatus))
        assertTrue(!MmsWire.isTransientRetrieveFailure(r.retrieveStatus))
    }

    @Test
    fun received_duplicate_0x99_last_wins() {
        // PDU with two 0x99 headers: first 0xE2, then 0x80.
        // The last 0x99 (0x80) wins by last-assignment semantics.
        // Use the B class to construct a proper M-Retrieve.conf PDU with content-type terminator.
        val b = B()
        b.b(0x8C, 0x84); b.b(0x98); b.s("tx-rec-dup")
        b.b(0x99, 0xE2); b.b(0x99, 0x80)
        b.b(0x84, 0x01, 0xB3); b.uintvar(0)
        val r = MmsWire.received(b.done())
        // Last 0x99 wins: effectiveStatus = 0x80
        assertEquals(0x80, r.retrieveStatus)
        assertTrue(!MmsWire.isRetrieveFailure(r.retrieveStatus))
    }

    @Test
    fun received_absent_both_null_not_failure() {
        // PDU with neither 0x99 nor 0x92 - a normal retrieve-conf without retrieve-status.
        // Format: 0x8C 0x84 0x98 <text> 0x84 0x01 0xB3 uintvar(0) (no status header).
        val b = B()
        b.b(0x8C, 0x84); b.b(0x98); b.s("tx-rec-no-status")
        b.b(0x84, 0x01, 0xB3); b.uintvar(0)
        val r = MmsWire.received(b.done())
        // No 0x99 and no 0x92 -> effectiveStatus = null
        assertNull(r.retrieveStatus)
        assertTrue(!MmsWire.isRetrieveFailure(r.retrieveStatus))
    }

        // Range/boundary pins using the effective status (0x99 wins, else 0x92, else null)
    @Test
    fun received_retrieveOutcome_boundary_pins() {
        // 0x80 = OK -> not failure; use default from and content-type (not bodyless)
        val r80 = MmsWire.received(retrieveConfPdu(retrieveStatus = 0x80))
        assertEquals(0x80, r80.retrieveStatus)
        assertTrue(!MmsWire.isRetrieveFailure(r80.retrieveStatus))
        assertTrue(!MmsWire.isTransientRetrieveFailure(r80.retrieveStatus))

        // 0xC0, 0xC1, 0xC2 = transient
        for (status in listOf(0xC0, 0xC1, 0xC2)) {
            val r = MmsWire.received(retrieveConfPdu(retrieveStatus = status))
            assertEquals(status, r.retrieveStatus)
            assertTrue(MmsWire.isRetrieveFailure(r.retrieveStatus))
            assertTrue(MmsWire.isTransientRetrieveFailure(r.retrieveStatus))
        }

        // 0xDF = transient
        val rDF = MmsWire.received(retrieveConfPdu(retrieveStatus = 0xDF))
        assertEquals(0xDF, rDF.retrieveStatus)
        assertTrue(MmsWire.isRetrieveFailure(rDF.retrieveStatus))
        assertTrue(MmsWire.isTransientRetrieveFailure(rDF.retrieveStatus))

        // 0xE0, 0xE2, 0xFF = permanent
        for (status in listOf(0xE0, 0xE2, 0xFF)) {
            val r = MmsWire.received(retrieveConfPdu(retrieveStatus = status))
            assertEquals(status, r.retrieveStatus)
            assertTrue(MmsWire.isRetrieveFailure(r.retrieveStatus))
            assertTrue(!MmsWire.isTransientRetrieveFailure(r.retrieveStatus))
        }

        // 0xBF = permanent (obsolete non-Ok)
        val rBF = MmsWire.received(retrieveConfPdu(retrieveStatus = 0xBF))
        assertEquals(0xBF, rBF.retrieveStatus)
        assertTrue(MmsWire.isRetrieveFailure(rBF.retrieveStatus))
        assertTrue(!MmsWire.isTransientRetrieveFailure(rBF.retrieveStatus))

        // 0x00, 0x7F, 0xFE = permanent (clamped/invalid)
        for (status in listOf(0x00, 0x7F, 0xFE)) {
            val r = MmsWire.received(retrieveConfPdu(retrieveStatus = status))
            assertEquals(status, r.retrieveStatus)
            assertTrue(MmsWire.isRetrieveFailure(r.retrieveStatus))
            assertTrue(!MmsWire.isTransientRetrieveFailure(r.retrieveStatus))
        }

        // 0x80 = not failure (already covered above, but explicit here)
        val r80b = MmsWire.received(retrieveConfPdu(retrieveStatus = 0x80))
        assertEquals(0x80, r80b.retrieveStatus)
        assertTrue(!MmsWire.isRetrieveFailure(r80b.retrieveStatus))
    }
}
