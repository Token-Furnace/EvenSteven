package org.evensteven.phone.sms.eligibility

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.charset.Charset

/** MMS wire format as real carriers send it. Unknown headers are skipped by the WSP value rule. */
internal object MmsWire {
    class Part(val type: String, val name: String?, val text: String?, val data: ByteArray)
    class Notice(val transactionId: String, val location: String, val from: String?)
    class Received(val transactionId: String?, val from: String?, val to: List<String>, val cc: List<String>, val parts: List<Part>, val messageId: String? = null, val retrieveStatus: Int? = null)
    /** Safe to log: position and header code, never content. */
    class Bad(val at: Int, val code: Int) : Exception("at=$at code=$code")

    /** Carrier answer cap for a received PDU: the 2 MiB absolute parse ceiling used by the feature-api codec. */
    const val MAX_RECEIVED_BYTES = 2 * 1024 * 1024

    /** Hard ceiling for a provider picture read before downscaling; the send output cap still governs the result. */
    const val MAX_SOURCE_IMAGE_BYTES = 8_000_000

    /**
     * Read at most [maxBytes] bytes, or null when the stream holds more.
     * Never reads beyond maxBytes+1, so an oversize stream cannot become an
     * unbounded read/allocation (D3, Refs #42 #450).
     */
    fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        require(maxBytes >= 0) { "maxBytes=$maxBytes" }
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val want = minOf(buffer.size.toLong(), maxBytes + 1L - total).toInt()
            if (want <= 0) return null
            val n = input.read(buffer, 0, want)
            if (n < 0) return out.toByteArray()
            if (n == 0) continue
            total += n
            if (total > maxBytes) return null
            out.write(buffer, 0, n)
        }
    }

    fun readBoundedFile(file: File, maxBytes: Int): ByteArray? = FileInputStream(file).use { readBounded(it, maxBytes) }

    private val KNOWN = mapOf(0x02 to "text/html", 0x03 to "text/plain", 0x1D to "image/gif", 0x1E to "image/jpeg", 0x1F to "image/tiff",
        0x20 to "image/png", 0x21 to "image/vnd.wap.wbmp", 0x23 to "application/vnd.wap.multipart.mixed", 0x26 to "application/vnd.wap.multipart.alternative", 0x33 to "application/vnd.wap.multipart.related")

    /**
      * WSP short code of [type] with the 0x80 well-known-media high bit set,
      * straight from [KNOWN]: image/gif 0x9D, image/jpeg 0x9E, image/tiff 0x9F,
      * image/png 0xA0, image/vnd.wap.wbmp 0xA1. A type the table does not know
      * falls back to image/jpeg (0x9E); [partTypeBytes] never asks for one,
      * it sends unknown types (a picked video) in the text form instead.
      */
    fun wireCode(type: String): Int = KNOWN.entries.firstOrNull { it.value == type }?.let { 0x80 or it.key } ?: 0x9E

    /** Part filename of [type]: image/jpeg keeps image.jpg, others image.<ext> (image/gif -> image.gif); video types keep video.<ext>. */
    /** Rebuild the sendable part from a stored provider part without changing its type or name. */
    fun storedPart(type: String, name: String?, data: ByteArray): Part =
        Part(type, name?.takeIf(String::isNotBlank) ?: fileNameOf(type), null, data)

    fun fileNameOf(type: String): String = when {
        type == "image/jpeg" -> "image.jpg"
        type.startsWith("video/") -> "video." + type.substringAfterLast('/')
        else -> "image." + type.substringAfterLast('/')
    }

    /**
     * Part Content-Type value bytes: the WSP short code for the known image
     * types, else the type itself as a NUL-terminated text value, so a type
     * the table does not know (a picked video/mp4) travels verbatim instead
     * of collapsing to the image/jpeg short code. [received] reads both
     * forms (short code >= 0x80, text until the NUL).
     */
    fun partTypeBytes(type: String): ByteArray =
        if (type in KNOWN.values) byteArrayOf(wireCode(type).toByte()) else (type + "\u0000").toByteArray()

    fun sendReq(tid: String, to: List<String>, text: String?, image: ByteArray?, imageType: String = "image/jpeg", imageName: String? = null): ByteArray {
        val o = ByteArrayOutputStream()
        fun b(vararg v: Int) = v.forEach(o::write)
        fun s(v: String) { o.write(v.toByteArray()); o.write(0) }
        b(0x8C, 0x80, 0x98); s(tid); b(0x8D, 0x92, 0x89, 0x01, 0x81)
        // OMA-TS-MMS_ENC-V1_3 section 8: device-address = ( global-phone-number "/TYPE=PLMN" ), e-mail = mailbox.
        to.forEach { b(0x97); s(if ('@' in it) it else "$it/TYPE=PLMN") }
        b(0x8A, 0x80, 0x8F, 0x81, 0x86, 0x81, 0x90, 0x81, 0x84)
        val ct = ByteArrayOutputStream().apply { write(0xB3); write(0x89); write("application/smil\u0000".toByteArray()); write(0x8A); write("<smil>\u0000".toByteArray()) }
        len(o, ct.size()); o.write(ct.toByteArray())
        val name = imageName ?: fileNameOf(imageType)
        val smil = "<smil><head><layout><root-layout/><region id=\"Image\" top=\"0\" left=\"0\" height=\"80%\" width=\"100%\" fit=\"meet\"/><region id=\"Text\" top=\"80%\" left=\"0\" height=\"20%\" width=\"100%\" fit=\"scroll\"/></layout></head><body><par dur=\"5000ms\">" +
            (if (image != null) "<img src=\"$name\" region=\"Image\"/>" else "") + (if (text != null) "<text src=\"text.txt\" region=\"Text\"/>" else "") + "</par></body></smil>"
        val parts = buildList {
            add(part("application/smil\u0000".toByteArray(), "smil.xml", "<smil>", smil.toByteArray()))
            if (image != null) add(part(partTypeBytes(imageType), name, "<image>", image))
            if (text != null) add(part(byteArrayOf(0x83.toByte(), 0x81.toByte(), 0xEA.toByte()), "text.txt", "<text>", text.toByteArray()))
        }
        uintvar(o, parts.size); parts.forEach(o::write)
        return o.toByteArray()
    }

    fun retrieved(tid: String): ByteArray = byteArrayOf(0x8C.toByte(), 0x83.toByte(), 0x98.toByte()) + tid.toByteArray() +
        // #1526: X-Mms-Report-Allowed = No (OMA-TS-MMS_ENC: field 0x11, No = 0x81).
        // Left out it counts as Yes, and the carrier may tell the sender that
        // the message was delivered.
        byteArrayOf(0, 0x8D.toByte(), 0x92.toByte(), 0x95.toByte(), 0x81.toByte(), 0x91.toByte(), 0x81.toByte())

    private fun part(type: ByteArray, name: String, cid: String, data: ByteArray): ByteArray {
        val h = ByteArrayOutputStream(); val c = type + byteArrayOf(0x85.toByte()) + name.toByteArray() + byteArrayOf(0)
        len(h, c.size); h.write(c); h.write(0xC0); h.write('"'.code); h.write(cid.toByteArray()); h.write(0); h.write(0x8E); h.write(name.toByteArray()); h.write(0)
        return ByteArrayOutputStream().apply { uintvar(this, h.size()); uintvar(this, data.size); write(h.toByteArray()); write(data) }.toByteArray()
    }
    private fun len(o: ByteArrayOutputStream, n: Int) { if (n < 31) o.write(n) else { o.write(31); uintvar(o, n) } }
    private fun uintvar(o: ByteArrayOutputStream, n: Int) { for (s in listOf(28, 21, 14, 7)) if (n ushr s != 0) o.write(((n ushr s) and 0x7F) or 0x80); o.write(n and 0x7F) }

    private class In(val d: ByteArray) {
        var p = 0
        fun more() = p < d.size
        fun peek() = if (more()) d[p].toInt() and 255 else throw Bad(p, -1)
        fun byte() = peek().also { p++ }
        fun take(n: Int): ByteArray { if (n < 0 || n > d.size - p) throw Bad(p, -2); return d.copyOfRange(p, p + n).also { p += n } }
        fun uintvar(): Int { var v = 0L; repeat(5) { val b = byte(); v = (v shl 7) or (b and 127).toLong(); if (b < 128) { if (v > 8_000_000) throw Bad(p, -3); return v.toInt() } }; throw Bad(p, -3) }
        fun length(): Int { val b = byte(); return when { b < 31 -> b; b == 31 -> uintvar(); else -> throw Bad(p, b) } }
        fun raw(): ByteArray { val s = p; while (peek() != 0) p++; return d.copyOfRange(s, p).also { p++ } }
        fun text(): String { var r = raw(); if (r.isNotEmpty() && (r[0].toInt() and 255) in listOf(0x7F, 0x22)) r = r.copyOfRange(1, r.size); return String(r) }
        fun int(): Int { val b = byte(); if (b >= 128) return b and 127; if (b > 4) throw Bad(p, b); return take(b).fold(0) { a, x -> (a shl 8) or (x.toInt() and 255) } }
        fun skip() { val b = peek(); when { b >= 128 -> p++; b >= 32 -> raw(); else -> take(length()) } }
        fun encoded(): String { if (peek() > 31) return text(); val n = length(); val e = p + n; if (e > d.size) throw Bad(p, -2); val cs = int(); if (p > e) throw Bad(p, -4); var r = d.copyOfRange(p, e); p = e
            var cut = r.size
            if (cs == 1000 || cs == 1015) {
                // UTF-16 family (1000 UTF_16BE, 1015 UTF_16): strip whole zero 16-bit units only,
                // never half a unit — byte-wise trim corrupts multi-byte values (XX 00 -> X).
                // A malformed odd-length value has no start-aligned unit pairing; leave it
                // untrimmed instead of misaligning the pair scan (parity guard).
                if (r.size % 2 == 0) {
                    while (cut >= 2 && r[cut - 2].toInt() == 0 && r[cut - 1].toInt() == 0) cut -= 2
                }
            } else {
                // Single-byte charsets (4 ISO_8859_1, default UTF_8): trailing NUL padding strip
                // as before, but found in one O(n) pass with a single copyOfRange.
                while (cut > 0 && r[cut - 1].toInt() == 0) cut -= 1
            }
            if (cut < r.size) r = r.copyOfRange(0, cut); return String(r, charset(cs)) }
        fun address() = encoded().substringBefore("/TYPE=")
        fun from(): String? { val n = length(); val e = p + n; if (e > d.size) throw Bad(p, -2); val r = if (byte() == 0x80) address() else null; p = e; return r }
        fun media(): String { val b = peek(); return if (b >= 128) { p++; KNOWN[b and 127] ?: "application/octet-stream" } else text().lowercase() }
    }
    private fun charset(c: Int): Charset = when (c) { 4 -> Charsets.ISO_8859_1; 1000 -> Charsets.UTF_16BE; 1015 -> Charsets.UTF_16; else -> Charsets.UTF_8 }

    private class Head { var tid: String? = null; var messageId: String? = null; var loc: String? = null; var from: String? = null; var retrieveStatus: Int? = null; var responseStatus: Int? = null; val to = mutableListOf<String>(); val cc = mutableListOf<String>() }
    private fun head(i: In, type: Int): Head {
        val h = Head(); if (i.byte() != 0x8C) throw Bad(0, 0x8C); i.byte().let { if (it != type) throw Bad(1, it) }
        while (i.more()) {
            val at = i.p; val f = i.peek()
            if (f < 128) { i.raw(); i.skip(); continue }
            i.p++
            try { when (f) {
                0x84 -> return h.also { i.p = at + 1 }
                0x98 -> h.tid = i.text(); 0x8B -> h.messageId = i.text(); 0x83 -> h.loc = i.text()
                0x89 -> h.from = i.from(); 0x97 -> h.to += i.address(); 0x82 -> h.cc += i.address()
                0x99 -> h.retrieveStatus = i.byte() // X-Mms-Retrieve-Status (octet)
                0x92 -> h.responseStatus = i.byte() // X-Mms-Response-Status (OK=0x80); fallback when 0x99 is absent
                else -> i.skip()
            } } catch (e: Bad) { throw Bad(at, f) }
        }
        return h
    }
    /** Known MMS PDU types other than M-Notification.ind (OMA-TS-MMS_ENC, X-Mms-Message-Type): sends, answers, delivery and read reports. */
    fun isOtherPdu(d: ByteArray): Boolean = d.size >= 2 && d[0] == 0x8C.toByte() && (d[1].toInt() and 255).let { it in 0x80..0x88 && it != 0x82 }
    fun notice(d: ByteArray): Notice { val h = head(In(d), 0x82); return Notice(h.tid ?: throw Bad(0, 0x98), h.loc ?: throw Bad(0, 0x83), h.from) }
    fun received(d: ByteArray): Received {
        val i = In(d); val h = head(i, 0x84)
        // Compute effective status: 0x99 wins, else 0x92, else null.
        // A carrier error response (X-Mms-Retrieve-Status != Ok) may omit a valid body.
        // Parse status-bearing header first; skip body parsing when it is a failure.
        val effectiveStatus = if (h.retrieveStatus != null) h.retrieveStatus else if (h.responseStatus != null) h.responseStatus else null
        if (isRetrieveFailure(effectiveStatus)) {
            return Received(h.tid, h.from, h.to, h.cc, emptyList(), h.messageId?.takeIf(String::isNotBlank), effectiveStatus)
        }
        if (i.peek() < 32) i.take(i.length()) else i.media()
        val n = i.uintvar(); if (n > 60) throw Bad(i.p, n)
        val parts = List(n) {
            val hl = i.uintvar(); val dl = i.uintvar(); val start = i.p; val end = start + hl
            var name: String? = null; var cs = 106
            val type = if (i.peek() in 0..31) { val l = i.length(); val e = i.p + l; val t = i.media()
                while (i.p < e) { val k = i.peek(); if (k < 128) { i.raw(); i.skip() } else { i.p++; when (k) { 0x81 -> cs = i.int(); 0x85, 0x97 -> name = i.text(); else -> i.skip() } } }
                i.p = e; t } else i.media()
            i.p = end
            val data = i.take(dl)
            Part(type, name, if (type == "text/plain") String(data, charset(cs)) else null, data)
        }
        return Received(h.tid, h.from, h.to, h.cc, parts, h.messageId?.takeIf(String::isNotBlank), effectiveStatus)
    }

    /**
     * X-Mms-Retrieve-Status (OMA-TS-MMS_ENC / WAP-209 MMS Encapsulation, M-Retrieve.conf header 0x99).
     * 0x80 = Ok. Transient failures 0xC0..0xDF are retryable; permanent failures 0xE0..0xFF
     * (and any other non-Ok value, including obsolete 0x81..0xBF) are treated as permanent
     * to avoid endless retries on unknown carrier codes.
     * Convention (AOSP PduHeaders / OMA WAP-209): Ok=0x80; transient 0xC0..0xDF
     * (Error-transient-failure=0xC0, message-not-found=0xC1, network-problem=0xC2);
     * permanent 0xE0..0xFF (failure=0xE0, service-denied=0xE1, message-not-found=0xE2,
     * content-unsupported=0xE3, ...).
     */
    const val RETRIEVE_STATUS_OK = 0x80
    fun isRetrieveFailure(status: Int?): Boolean = status != null && status != RETRIEVE_STATUS_OK
    fun isTransientRetrieveFailure(status: Int?): Boolean = status != null && status in 0xC0..0xDF
    /** Response status of M-Send.conf: 0x80 is accepted. -1 when absent. */
    fun sendStatus(d: ByteArray?): Int { if (d == null) return -1; val i = In(d); return try { i.byte(); i.byte(); while (i.more()) { val f = i.byte(); if (f == 0x92) return i.byte(); i.skip() }; -1 } catch (e: Bad) { -2 } }

    /**
     * Honest outcome of one M-Send.conf answer (D1, Refs #450 #42), mirroring
     * the SIP precedent that nothing but a 2xx can produce SENT: only
     * carrier-accepted (0x80) may be [ACCEPTED]. [FAILED] offers a resend, so
     * it needs proof that the carrier does not have the message: a readable
     * refusal, or a platform error of [neverTaken]. Everything else is
     * [UNCONFIRMED], never shown as sent and never offered for a resend.
     */
    enum class SendOutcome { ACCEPTED, UNCONFIRMED, FAILED }

    fun sendOutcome(ok: Boolean, st: Int, code: Int = 0): SendOutcome = when {
        st >= 0 && st != 0x80 -> SendOutcome.FAILED
        ok && st == 0x80 -> SendOutcome.ACCEPTED
        !ok && st < 0 && neverTaken(code) -> SendOutcome.FAILED
        else -> SendOutcome.UNCONFIRMED
    }

    /**
     * SmsManager.MMS_ERROR_* results that prove the message was not taken:
     * 7..12 (configuration, no data network, invalid or inactive SIM, data
     * disabled, MMS disabled by the carrier), refusals before the upload.
     *
     * HTTP_FAILURE (4) proves nothing, whatever the status. The platform
     * tries the upload again by itself and reports only the last attempt
     * (AOSP MmsRequest.execute), so the carrier may have accepted an earlier
     * one (issue #952). RFC 9110 section 15.5: "The 4xx (Client Error) class
     * of status code indicates that the client seems to have erred", which
     * is an answer to that one request only. The same holds for
     * UNABLE_CONNECT_MMS (3) and INVALID_APN (2). IO_ERROR (5) is also
     * reported when the carrier's answer could not be handed to us.
     */
    private fun neverTaken(code: Int): Boolean = code in 7..12

    /**
     * True only for the negative resp_st marker MmsLive writes on the
     * UNCONFIRMED branch (-1/-2). FAILED branches never write a negative
     * resp_st.
     */
    fun isUnconfirmedRespStatus(respSt: Int?): Boolean = respSt != null && respSt < 0
}
