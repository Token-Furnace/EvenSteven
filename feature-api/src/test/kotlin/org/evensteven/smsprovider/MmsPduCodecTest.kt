package org.evensteven.smsprovider

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for [MmsPduCodec] (issue #42 MMS PDU slice).
 *
 * Covers M-Send.req round-trip/encode, M-Notification.ind decode,
 * M-Retrieve.conf multipart decode, size-cap enforcement, and
 * fail-closed behavior on truncated/malformed/negative-length inputs.
 */
class MmsPduCodecTest {

    private val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte(), 0x00, 0x01, 0x02)

    private fun assertEncodeOk(result: MmsPduCodec.MmsEncodeResult): ByteArray {
        assertTrue("expected Ok but was $result", result is MmsPduCodec.MmsEncodeResult.Ok)
        return (result as MmsPduCodec.MmsEncodeResult.Ok).bytes
    }

    private fun <T> assertDecodeOk(result: MmsPduCodec.MmsDecodeResult<T>): T {
        assertTrue("expected Ok but was $result", result is MmsPduCodec.MmsDecodeResult.Ok)
        return (result as MmsPduCodec.MmsDecodeResult.Ok<T>).value
    }

    private fun <T> assertDecodeErr(
        result: MmsPduCodec.MmsDecodeResult<T>,
        expected: MmsPduCodec.MmsPduDecodeError,
    ) {
        assertTrue("expected Err($expected) but was $result", result is MmsPduCodec.MmsDecodeResult.Err)
        assertEquals(expected, (result as MmsPduCodec.MmsDecodeResult.Err).error)
    }

    // ---------------- M-Send.req encode ----------------

    @Test
    fun sendReq_singleRecipient_textOnly_roundTripsViaRetrieveShape() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-1",
            to = listOf("+15551234567"),
            text = MmsPduCodec.TextPartInput("Hello MMS"),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 30_000))
        // Decode as a generic PDU by re-wrapping as retrieve.conf? No - different message type.
        // Instead verify structure by decoding the body manually via a retrieve-conf wrapper:
        // We encode a retrieve-conf-like byte stream by patching the message type.
        val patched = bytes.copyOf()
        // byte[0] is HDR_MESSAGE_TYPE (0x8C), byte[1] is type value
        assertEquals(0x8C.toByte(), patched[0])
        assertEquals(0x80.toByte(), patched[1]) // M-Send.req
        patched[1] = 0x84.toByte() // M-Retrieve.conf
        val decoded = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(patched, 30_000))
        assertEquals(listOf("+15551234567"), decoded.to)
        assertEquals(1, decoded.parts.size)
        assertEquals("text/plain", decoded.parts[0].contentType)
        assertEquals("Hello MMS", String(decoded.parts[0].data, Charsets.UTF_8))
    }

    @Test
    fun sendReq_groupRecipients_textAndJpegAttachment() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-group",
            to = listOf("+15550001111", "+15550002222"),
            cc = listOf("+15550003333"),
            subject = "Group pic",
            text = MmsPduCodec.TextPartInput("Hi all"),
            attachments = listOf(
                MmsPduCodec.AttachmentPartInput(
                    contentType = "image/jpeg",
                    data = jpegBytes,
                    name = "photo.jpg",
                    contentId = "<img1>",
                ),
            ),
            deliveryReport = true,
            readReport = true,
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 50_000))
        val patched = bytes.copyOf()
        patched[1] = 0x84.toByte() // as retrieve-conf for decode
        val decoded = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(patched, 50_000))
        assertEquals(listOf("+15550001111", "+15550002222"), decoded.to)
        assertEquals(listOf("+15550003333"), decoded.cc)
        assertEquals("Group pic", decoded.subject)
        assertEquals(2, decoded.parts.size)
        assertEquals("text/plain", decoded.parts[0].contentType)
        assertEquals("Hi all", String(decoded.parts[0].data, Charsets.UTF_8))
        assertEquals("image/jpeg", decoded.parts[1].contentType)
        assertArrayEquals(jpegBytes, decoded.parts[1].data)
        assertEquals("photo.jpg", decoded.parts[1].name)
        assertEquals("<img1>", decoded.parts[1].contentId)
    }

    @Test
    fun sendReq_utf8Emoji_roundTrip() {
        val text = "Hello 👋 family 🌍 — café"
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-emoji",
            to = listOf("+15559990000"),
            subject = "Résumé 🌟",
            text = MmsPduCodec.TextPartInput(text),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 30_000))
        val patched = bytes.copyOf()
        patched[1] = 0x84.toByte()
        val decoded = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(patched, 30_000))
        assertEquals("Résumé 🌟", decoded.subject)
        assertEquals(text, String(decoded.parts[0].data, Charsets.UTF_8))
    }

    @Test
    fun sendReq_oversizedPayload_rejected() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-big",
            to = listOf("+15551234567"),
            text = MmsPduCodec.TextPartInput("A".repeat(500)),
        )
        val result = MmsPduCodec.encodeSendReq(req, maxMessageBytes = 100)
        assertTrue(result is MmsPduCodec.MmsEncodeResult.Err)
        val err = (result as MmsPduCodec.MmsEncodeResult.Err).error
        assertEquals(MmsPduCodec.MmsPduEncodeError.MessageTooLarge, err)
    }

    @Test
    fun sendReq_noRecipients_rejected() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-none",
            to = emptyList(),
            text = MmsPduCodec.TextPartInput("hi"),
        )
        val result = MmsPduCodec.encodeSendReq(req, maxMessageBytes = 10_000)
        assertTrue(result is MmsPduCodec.MmsEncodeResult.Err)
        assertEquals(
            MmsPduCodec.MmsPduEncodeError.NoRecipients,
            (result as MmsPduCodec.MmsEncodeResult.Err).error,
        )
    }

    @Test
    fun sendReq_noParts_rejected() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-empty",
            to = listOf("+15551234567"),
            text = null,
            attachments = emptyList(),
        )
        val result = MmsPduCodec.encodeSendReq(req, maxMessageBytes = 10_000)
        assertTrue(result is MmsPduCodec.MmsEncodeResult.Err)
        assertEquals(
            MmsPduCodec.MmsPduEncodeError.NoParts,
            (result as MmsPduCodec.MmsEncodeResult.Err).error,
        )
    }

    @Test
    fun sendReq_blankTransactionId_rejected() {
        val req = MmsPduCodec.SendReq(
            transactionId = " ",
            to = listOf("+15551234567"),
            text = MmsPduCodec.TextPartInput("hi"),
        )
        val result = MmsPduCodec.encodeSendReq(req, maxMessageBytes = 10_000)
        assertTrue(result is MmsPduCodec.MmsEncodeResult.Err)
        assertEquals(
            MmsPduCodec.MmsPduEncodeError.InvalidHeader,
            (result as MmsPduCodec.MmsEncodeResult.Err).error,
        )
    }

    // ---------------- M-Notification.ind decode ----------------

    private fun buildNotificationInd(
        transactionId: String = "tx-notif",
        contentLocation: String = "http://mmsc.example.com/mms/123",
        messageSize: Long? = 42000,
        expirySeconds: Long? = 3600,
        from: String? = "+15551112222",
        subject: String? = "Hi",
    ): ByteArray {
        val b = ByteArrayBuilder()
        b.writeByte(0x8C) // X-Mms-Message-Type
        b.writeByte(0x82) // m-notification-ind
        b.writeByte(0x98) // X-Mms-Transaction-Id
        b.writeTextString(transactionId)
        b.writeByte(0x8D) // X-Mms-MMS-Version
        b.writeByte(0x92) // 1.2
        b.writeByte(0x83) // Content-Location
        b.writeTextString(contentLocation)
        if (messageSize != null) {
            b.writeByte(0x8E) // X-Mms-Message-Size
            b.writeLongInteger(messageSize)
        }
        if (expirySeconds != null) {
            b.writeByte(0x88) // X-Mms-Expiry
            val expiryPayload = ByteArrayBuilder()
            expiryPayload.writeByte(0x81) // absolute token (we'll treat as seconds in our decoder)
            expiryPayload.writeLongInteger(expirySeconds)
            val ep = expiryPayload.toByteArray()
            b.writeValueLength(ep.size)
            b.writeBytes(ep)
        }
        if (from != null) {
            b.writeByte(0x89) // From
            val fromPayload = ByteArrayBuilder()
            fromPayload.writeEncodedStringValue(from)
            val fp = fromPayload.toByteArray()
            b.writeValueLength(fp.size)
            b.writeBytes(fp)
        }
        if (subject != null) {
            b.writeByte(0x96) // Subject
            b.writeEncodedStringValue(subject)
        }
        return b.toByteArray()
    }

    /** Local builder mirroring codec's writer for test fixture construction. */
    private class ByteArrayBuilder {
        private val buf = ArrayList<Byte>(128)
        fun toByteArray(): ByteArray = ByteArray(buf.size) { i -> buf[i] }
        fun writeByte(v: Int) { buf.add((v and 0xFF).toByte()) }
        fun writeBytes(bytes: ByteArray) { for (bb in bytes) buf.add(bb) }
        fun writeUintVar(value: Long) {
            require(value >= 0)
            if (value < 0x80) { writeByte(value.toInt()); return }
            val bytes = ArrayList<Int>(5)
            var v = value
            bytes.add((v and 0x7F).toInt())
            v = v ushr 7
            while (v > 0) { bytes.add(((v and 0x7F) or 0x80).toInt()); v = v ushr 7 }
            for (i in bytes.size - 1 downTo 0) writeByte(bytes[i])
        }
        fun writeValueLength(len: Int) {
            require(len >= 0)
            if (len < 31) writeByte(len) else { writeByte(31); writeUintVar(len.toLong()) }
        }
        fun writeTextString(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            for (b in bytes) require(b.toInt() != 0)
            writeBytes(bytes); writeByte(0x00)
        }
        fun writeEncodedStringValue(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val isAscii = bytes.all { (it.toInt() and 0xFF) in 0x20..0x7E }
            if (isAscii) { writeTextString(text) } else {
                val inner = ByteArrayBuilder()
                inner.writeByte(0xEA) // UTF-8 charset well-known
                inner.writeBytes(bytes)
                val innerBytes = inner.toByteArray()
                writeValueLength(innerBytes.size)
                writeBytes(innerBytes)
            }
        }
        fun writeLongInteger(value: Long) {
            require(value >= 0)
            if (value == 0L) { writeByte(1); writeByte(0); return }
            var n = 0; var v = value
            while (v != 0L) { n++; v = v ushr 8 }
            writeByte(n)
            for (i in n - 1 downTo 0) writeByte(((value ushr (i * 8)) and 0xFF).toInt())
        }
    }

    @Test
    fun notificationInd_decodesValidPdu() {
        val bytes = buildNotificationInd()
        val n = assertDecodeOk(MmsPduCodec.decodeNotificationInd(bytes))
        assertEquals("tx-notif", n.transactionId)
        assertEquals("http://mmsc.example.com/mms/123", n.contentLocation)
        assertEquals(42000L, n.messageSize)
        assertEquals(3600L, n.expirySeconds)
        assertEquals("+15551112222", n.from)
        assertEquals("Hi", n.subject)
    }

    @Test
    fun notificationInd_missingContentLocation_failsClosed() {
        // Build without content-location
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x82)
        b.writeByte(0x98); b.writeTextString("tx1")
        b.writeByte(0x8D); b.writeByte(0x92)
        // no content-location
        val r = MmsPduCodec.decodeNotificationInd(b.toByteArray())
        assertTrue(r is MmsPduCodec.MmsDecodeResult.Err)
    }

    @Test
    fun notificationInd_wrongMessageType_rejected() {
        val bytes = buildNotificationInd()
        val mutated = bytes.copyOf()
        mutated[1] = 0x84.toByte() // retrieve-conf, not notif
        val r = MmsPduCodec.decodeNotificationInd(mutated)
        assertDecodeErr(r, MmsPduCodec.MmsPduDecodeError.UnsupportedMessageType)
    }

    // ---------------- M-Retrieve.conf decode ----------------

    private fun buildRetrieveConf(
        transactionId: String? = "tx-r",
        from: String? = "+15550001111",
        to: List<String> = listOf("+15550002222"),
        cc: List<String> = emptyList(),
        subject: String? = "Subject",
        text: String = "Hello",
        jpeg: ByteArray? = jpegBytes,
    ): ByteArray {
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x84) // retrieve-conf
        b.writeByte(0x8D); b.writeByte(0x92) // version
        if (transactionId != null) { b.writeByte(0x98); b.writeTextString(transactionId) }
        b.writeByte(0x8B); b.writeTextString("msg-1") // message-id
        if (from != null) {
            b.writeByte(0x89)
            val fp = ByteArrayBuilder(); fp.writeEncodedStringValue(from); val f = fp.toByteArray()
            b.writeValueLength(f.size); b.writeBytes(f)
        }
        for (addr in to) { b.writeByte(0x97); b.writeEncodedStringValue(addr) }
        for (addr in cc) { b.writeByte(0x82); b.writeEncodedStringValue(addr) }
        b.writeByte(0x85) // Date
        b.writeLongInteger(1_700_000_000L)
        if (subject != null) { b.writeByte(0x96); b.writeEncodedStringValue(subject) }

        // Content-Type (multipart/related)
        val ct = ByteArrayBuilder()
        ct.writeByte(0xB3) // application/vnd.wap.multipart.related (well-known)
        val ctBytes = ct.toByteArray()
        b.writeByte(0x84) // Content-Type header
        b.writeValueLength(ctBytes.size)
        b.writeBytes(ctBytes)

        // Body
        val parts = mutableListOf<Pair<ByteArray, ByteArray>>()
        val textData = text.toByteArray(Charsets.UTF_8)
        val textHeaders = ByteArrayBuilder()
        textHeaders.writeTextString("text/plain")
        parts.add(textHeaders.toByteArray() to textData)
        if (jpeg != null) {
            val imgHeaders = ByteArrayBuilder()
            imgHeaders.writeTextString("image/jpeg")
            imgHeaders.writeByte(0x85); imgHeaders.writeTextString("photo.jpg")
            parts.add(imgHeaders.toByteArray() to jpeg)
        }
        b.writeUintVar(parts.size.toLong())
        for ((h, d) in parts) {
            b.writeUintVar(h.size.toLong())
            b.writeUintVar(d.size.toLong())
            b.writeBytes(h)
            b.writeBytes(d)
        }
        return b.toByteArray()
    }

    @Test
    fun retrieveConf_decodesMultipartTextAndJpeg() {
        val bytes = buildRetrieveConf()
        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(bytes))
        assertEquals("tx-r", r.transactionId)
        assertEquals("msg-1", r.messageId)
        assertEquals("+15550001111", r.from)
        assertEquals(listOf("+15550002222"), r.to)
        assertEquals("Subject", r.subject)
        assertEquals(1_700_000_000L, r.dateSeconds)
        assertEquals(2, r.parts.size)
        assertEquals("text/plain", r.parts[0].contentType)
        assertEquals("Hello", String(r.parts[0].data, Charsets.UTF_8))
        assertEquals("image/jpeg", r.parts[1].contentType)
        assertArrayEquals(jpegBytes, r.parts[1].data)
        assertEquals("photo.jpg", r.parts[1].name)
    }

    @Test
    fun retrieveConf_groupRecipients() {
        val bytes = buildRetrieveConf(to = listOf("+1", "+2"), cc = listOf("+3"))
        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(bytes))
        assertEquals(listOf("+1", "+2"), r.to)
        assertEquals(listOf("+3"), r.cc)
    }

    @Test
    fun retrieveConf_utf8SubjectAndEmojiBody() {
        val emoji = "Café ☕️"
        val bytes = buildRetrieveConf(subject = "Résumé 🌟", text = emoji, jpeg = null)
        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(bytes))
        assertEquals("Résumé 🌟", r.subject)
        assertEquals(emoji, String(r.parts[0].data, Charsets.UTF_8))
    }

    // ---------------- fail-closed / malformed / fuzz ----------------

    @Test
    fun decode_empty_isTruncated() {
        assertDecodeErr(MmsPduCodec.decodeNotificationInd(ByteArray(0)), MmsPduCodec.MmsPduDecodeError.Truncated)
        assertDecodeErr(MmsPduCodec.decodeRetrieveConf(ByteArray(0)), MmsPduCodec.MmsPduDecodeError.Truncated)
    }

    @Test
    fun decode_truncatedHeader_failsClosed() {
        val full = buildNotificationInd()
        // Every truncation must never throw; truncations that cut inside mandatory
        // fields (before content-location is complete) must fail-closed.
        // Full layout: type(2) + tid(2+8+1=11) + ver(2) + content-location(2+31+1=34) = 49 bytes
        val mandatoryEnd = 46 // conservative: before content-location value is fully parsed in this fixture
        var errCount = 0
        for (cut in 1 until full.size) {
            val truncated = full.copyOf(cut)
            val r = try {
                MmsPduCodec.decodeNotificationInd(truncated)
            } catch (t: Throwable) {
                throw AssertionError("threw on cut=$cut: $t", t)
            }
            if (r is MmsPduCodec.MmsDecodeResult.Err) errCount++
            if (cut < mandatoryEnd) {
                assertTrue("cut=$cut (within mandatory region) should fail but was $r", r is MmsPduCodec.MmsDecodeResult.Err)
            }
        }
        // Sanity: most truncations must fail (not silently produce Ok with garbage)
        assertTrue("expected most truncations to fail, got errCount=$errCount of ${full.size - 1}", errCount >= (full.size - 1) / 2)
    }

    @Test
    fun decode_oversizedInput_rejectedWithoutOom() {
        // Do not actually allocate 10MB; just pass a length claim via a small array with a tiny maxBytes.
        val bytes = buildNotificationInd()
        val r = MmsPduCodec.decodeNotificationInd(bytes, maxBytes = 5)
        assertDecodeErr(r, MmsPduCodec.MmsPduDecodeError.Oversized)
    }

    @Test
    fun decode_malformedUintVar_failsClosed() {
        // Build a retrieve-conf with a multipart body where nParts uintvar is 5 bytes all continuation (malformed)
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x84) // retrieve-conf
        b.writeByte(0x8D); b.writeByte(0x92)
        // content-type header
        val ct = ByteArrayBuilder(); ct.writeByte(0xA3) // multipart/mixed
        val ctBytes = ct.toByteArray()
        b.writeByte(0x84); b.writeValueLength(ctBytes.size); b.writeBytes(ctBytes)
        // malformed uintvar for part count: 5 continuation bytes
        b.writeByte(0xFF); b.writeByte(0xFF); b.writeByte(0xFF)
        b.writeByte(0xFF); b.writeByte(0xFF)
        val r = MmsPduCodec.decodeRetrieveConf(b.toByteArray())
        assertTrue("expected Err but was $r", r is MmsPduCodec.MmsDecodeResult.Err)
    }

    @Test
    fun decode_negativeOrHugePartLength_failsClosed() {
        // Craft a multipart with dataLen = 0x7FFFFFFF (huge) but no actual data
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x84) // retrieve-conf
        b.writeByte(0x8D); b.writeByte(0x92)
        val ct = ByteArrayBuilder(); ct.writeByte(0xA3)
        val ctBytes = ct.toByteArray()
        b.writeByte(0x84); b.writeValueLength(ctBytes.size); b.writeBytes(ctBytes)
        b.writeUintVar(1) // 1 part
        b.writeUintVar(5) // headersLen
        // huge dataLen encoded as uintvar (0x7FFFFFFF)
        b.writeUintVar(0x7FFFFFFF)
        // minimal headers
        b.writeTextString("text/plain")
        // no data bytes (truncated relative to claim)
        val r = MmsPduCodec.decodeRetrieveConf(b.toByteArray())
        assertTrue("expected Err but was $r", r is MmsPduCodec.MmsDecodeResult.Err)
    }

    @Test
    fun decode_garbageFuzz_neverThrows() {
        val seeds = listOf(
            byteArrayOf(0x00),
            byteArrayOf(0x8C.toByte()),
            byteArrayOf(0x8C.toByte(), 0x82.toByte()),
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            ByteArray(64) { 0x41 },
            ByteArray(256) { i -> i.toByte() },
        )
        // also random-ish deterministic fuzz
        val rnd = java.util.Random(42)
        val randoms = (0 until 50).map {
            val len = rnd.nextInt(200)
            ByteArray(len).also { rnd.nextBytes(it) }
        }
        val all = seeds + randoms
        for (input in all) {
            val r1 = try {
                MmsPduCodec.decodeNotificationInd(input)
            } catch (t: Throwable) {
                throw AssertionError("notificationInd threw on ${input.size} bytes: $t", t)
            }
            val r2 = try {
                MmsPduCodec.decodeRetrieveConf(input)
            } catch (t: Throwable) {
                throw AssertionError("retrieveConf threw on ${input.size} bytes: $t", t)
            }
            assertTrue(r1 is MmsPduCodec.MmsDecodeResult.Err)
            assertTrue(r2 is MmsPduCodec.MmsDecodeResult.Err)
        }
    }

    @Test
    fun decode_retrieveConf_truncatedBody_failsClosed() {
        val full = buildRetrieveConf()
        for (cut in listOf(full.size - 1, full.size - 2, full.size / 2)) {
            if (cut <= 0) continue
            val truncated = full.copyOf(cut)
            val r = MmsPduCodec.decodeRetrieveConf(truncated)
            assertTrue("cut=$cut should fail but was $r", r is MmsPduCodec.MmsDecodeResult.Err)
        }
    }
}
