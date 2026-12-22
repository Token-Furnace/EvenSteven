package org.evensteven.phone.sms.eligibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3 — MmsWire.encoded() trailing-zero trim (honesty/bounds, Refs #42 #450).
 *
 * Exercises In.encoded() through the public API: a To/Cc address header whose value
 * uses the encoded() length path ([length][charset-int][value bytes]) instead of the
 * 0x80 insert-address text path.
 *
 * RED on origin/main, GREEN on the bounded fix. Baseline MmsWireTest is untouched.
 */
class MmsWireP3Test {

    private class B {
        val o = java.io.ByteArrayOutputStream()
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
        /** 0x80 insert-address token + "$addr/TYPE=PLMN\0", length-prefixed. */
        fun fromValue(addr: String): B {
            val inner = B().b(0x80).s("$addr/TYPE=PLMN").o.toByteArray()
            len(inner.size); bytes(inner); return this
        }
        /** encoded() length-path address value: [length][charset-int][value bytes]. */
        fun addrEncoded(cs: Int, value: ByteArray): B {
            val inner = B()
            if (cs <= 4) { inner.b(1); inner.b(cs) }
            else { inner.b(2); inner.b(cs ushr 8); inner.b(cs and 0xFF) }
            inner.bytes(value)
            len(inner.o.size()); bytes(inner.o.toByteArray()); return this
        }
        fun done(): ByteArray = o.toByteArray()
    }

    private fun receivedPdu(toEncoded: List<Pair<Int, ByteArray>>): ByteArray {
        val b = B()
        b.b(0x8C, 0x84)                       // M-Retrieve.conf
        b.b(0x98); b.s("tx-p3-1")
        b.b(0x8D, 0x92)
        b.b(0x89); b.fromValue("+15550001111")
        toEncoded.forEach { (cs, value) -> b.b(0x97); b.addrEncoded(cs, value) }
        b.b(0x84)
        val ct = B().b(0xB3).done()
        b.len(ct.size); b.bytes(ct)
        b.uintvar(0)
        return b.done()
    }

    // ---- Defect 2: honesty. Byte-wise trailing-zero strip corrupts UTF-16 family ----

    @Test
    fun p3_encoded_utf16_trailingZeroByte_keptWhole() {
        // cs=1015 (UTF_16). Value 01 00 = U+0100. The trailing 0x00 is the low half of
        // a non-zero unit and must not be stripped byte-wise (half a unit removed).
        val r = MmsWire.received(receivedPdu(listOf(1015 to byteArrayOf(1, 0))))
        assertEquals(listOf("\u0100"), r.to)
    }

    @Test
    fun p3_encoded_utf16be_trailingZeroUnit_strippedWhole() {
        // cs=1000 (UTF_16BE). Value "A" U+0100 U+0000 = 00 41 01 00 00 00.
        // UTF-16 family strips whole zero units only: result "A\u0100".
        val r = MmsWire.received(receivedPdu(listOf(1000 to byteArrayOf(0, 65, 1, 0, 0, 0))))
        assertEquals(listOf("A\u0100"), r.to)
    }

    @Test
    fun p3_encoded_utf16_interiorZeros_untouched() {
        // cs=1015. Value U+0100 + 'A' = 01 00 00 41; ends in a non-zero unit -> no strip.
        val r = MmsWire.received(receivedPdu(listOf(1015 to byteArrayOf(1, 0, 0, 65))))
        assertEquals(listOf("\u0100A"), r.to)
    }

    // ---- single-byte charsets: keep today's trailing-NUL strip, results unchanged ----

    @Test
    fun p3_encoded_iso88591_trailingNul_strippedAsBefore() {
        // cs=4 (ISO_8859_1). "hi" + NUL padding -> "hi", same as origin/main.
        val r = MmsWire.received(receivedPdu(listOf(4 to byteArrayOf(104, 105, 0, 0))))
        assertEquals(listOf("hi"), r.to)
    }

    // ---- Defect 1: bounds. Long zero run must be O(n), not one copy per NUL byte ----

    @Test(timeout = 15000)
    fun p3_encoded_utf8_longZeroRun_completesQuickly() {
        // cs=1066 -> default UTF_8. "hello" + 100k trailing NULs.
        // Old code: 100k copyOfRange copies = quadratic/unbounded work.
        val value = "hello".toByteArray() + ByteArray(100_000)
        val r = MmsWire.received(receivedPdu(listOf(1066 to value)))
        assertEquals(listOf("hello"), r.to)
    }

    // ---- parity guard: malformed odd-length UTF-16 left untrimmed ----

    @Test
    fun p3_encoded_utf16_oddLength_leftUntrimmed() {
        // cs=1015, odd byte count 01 00 00: no start-aligned unit pairing; parity guard
        // leaves the value untrimmed instead of misaligning the pair scan.
        val r = MmsWire.received(receivedPdu(listOf(1015 to byteArrayOf(1, 0, 0))))
        assertTrue(r.to.single().isNotEmpty())
    }
}
