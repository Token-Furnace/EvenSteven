package org.evensteven.phone.sms.eligibility

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Draft acceptance tests for issue #1150: the SIM PDU must carry image/gif
 * (WSP short code 0x1D, on the wire 0x9D) with the real file name and the
 * exact bytes, and the SMIL must reference that name.
 *
 * EXPECTED API (Seat 1): MmsWire.sendReq gains the content type and file name,
 * e.g.
 *   sendReq(tid, to, text, image, contentType: String = "image/jpeg",
 *           fileName: String = "image.jpg")
 * or a matching overload. The four-argument calls in MmsWireTest must keep
 * compiling and producing the current JPEG PDU. If Seat 1 names the parameters
 * differently, change only the sendGif() helper below.
 *
 * This file will NOT compile against HEAD: the six-argument call does not exist
 * yet. The first test only exercises MmsWire.received, which already knows 0x1D
 * -> image/gif, and compiles today.
 */
class MmsWireGifPduTest {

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
            val tmp = mutableListOf<Int>()
            var v = n
            do { tmp.add(v and 0x7F); v = v ushr 7 } while (v != 0)
            for (i in tmp.size - 1 downTo 0) o.write(tmp[i] or if (i == 0) 0 else 0x80)
            return this
        }
        fun done(): ByteArray = o.toByteArray()
    }

    /** Same shape MmsWire.part() writes: an inner value length, the short code, the name. */
    private fun gifPartHeader(name: String): ByteArray {
        val value = byteArrayOf(0x9D.toByte(), 0x85.toByte()) + name.toByteArray() + byteArrayOf(0)
        val h = B().len(value.size).bytes(value)
        return h.done()
    }

    private fun retrieveConfWithGif(tid: String, gif: ByteArray, name: String = "image.gif"): ByteArray {
        val w = B()
        w.b(0x8C, 0x84) // M-Retrieve.conf
        w.b(0x98); w.s(tid)
        w.b(0x89)
        val from = byteArrayOf(0x80.toByte()) + "+15550001111/TYPE=PLMN".toByteArray() + byteArrayOf(0)
        w.len(from.size); w.bytes(from)
        w.b(0x97); w.s("+15552223333/TYPE=PLMN")
        w.b(0x84)
        val ct = byteArrayOf(0xB3.toByte()) + "application/smil\u0000".toByteArray() +
            byteArrayOf(0x8A.toByte()) + "<smil>\u0000".toByteArray()
        w.len(ct.size); w.bytes(ct)
        w.uintvar(1)
        val ph = gifPartHeader(name)
        w.uintvar(ph.size); w.uintvar(gif.size); w.bytes(ph); w.bytes(gif)
        return w.done()
    }

    private fun sendGif(tid: String, to: List<String>, text: String?, gif: ByteArray): ByteArray =
        MmsWire.sendReq(tid, to, text, gif, "image/gif", "image.gif")

    private fun ByteArray.containsSequence(other: ByteArray): Boolean {
        if (other.size > size) return false
        outer@ for (i in 0..size - other.size) {
            for (j in other.indices) if (this[i + j] != other[j]) continue@outer
            return true
        }
        return false
    }

    @Test
    fun decoderAlreadyReadsAGifPartWrittenInTheGeneralForm() {
        // Green on HEAD: MmsWire.received maps 0x1D -> image/gif (MmsWire.kt:47)
        // and reads the 0x85 name parameter. The encoder is what writes 0x9E.
        val gif = GifFrameCounter.fixture(3)
        val r = MmsWire.received(retrieveConfWithGif("tx-gif-1", gif))
        assertEquals("tx-gif-1", r.transactionId)
        assertEquals("+15550001111", r.from)
        assertEquals(listOf("+15552223333"), r.to)
        assertEquals(1, r.parts.size)
        assertEquals("image/gif", r.parts.single().type)
        assertEquals("image.gif", r.parts.single().name)
        assertArrayEquals(gif, r.parts.single().data)
        assertEquals(3, GifFrameCounter.frameCount(r.parts.single().data))
    }

    @Test
    fun sendReq_gifKeepsGifTypeNameAndBytesAndTheSmilName() {
        val gif = GifFrameCounter.fixture(10)
        val wire = sendGif("Tgif", listOf("+15550001111"), "see it", gif)
        val patched = wire.copyOf().also { it[1] = 0x84.toByte() } // decode as M-Retrieve.conf
        val r = MmsWire.received(patched)

        val image = r.parts.first { it.type == "image/gif" }
        assertEquals("image.gif", image.name)
        assertArrayEquals(gif, image.data)
        assertEquals(10, GifFrameCounter.frameCount(image.data))

        // The SMIL must reference the real name, not the old image.jpg.
        val smil = r.parts.first { it.type == "application/smil" }.data.toString(Charsets.UTF_8)
        assertTrue("SMIL must reference image.gif: $smil", smil.contains("<img src=\"image.gif\""))
        assertFalse("SMIL must not reference image.jpg for this part: $smil", smil.contains("image.jpg"))

        // The short code on the wire is 0x9D (0x1D | 0x80), with the name parameter.
        val bare = byteArrayOf(0x9D.toByte(), 0x85.toByte()) + "image.gif\u0000".toByteArray()
        val inner = byteArrayOf(0x0C.toByte()) + bare
        assertTrue(
            "wire must contain the 0x9D/0x85 image.gif part header",
            wire.containsSequence(inner) || wire.containsSequence(bare),
        )
    }

    @Test
    fun sendReq_gifWithTextKeepsTextAndImageAndBothSmilSources() {
        val gif = GifFrameCounter.fixture(2)
        val wire = sendGif("Tgif2", listOf("+15550001111"), "look at this", gif)
        val patched = wire.copyOf().also { it[1] = 0x84.toByte() }
        val r = MmsWire.received(patched)

        assertEquals("look at this", r.parts.first { it.type == "text/plain" }.text)
        val image = r.parts.first { it.type == "image/gif" }
        assertEquals("image.gif", image.name)
        assertArrayEquals(gif, image.data)

        val smil = r.parts.first { it.type == "application/smil" }.data.toString(Charsets.UTF_8)
        assertTrue(smil.contains("<img src=\"image.gif\""))
        assertTrue(smil.contains("<text src=\"text.txt\""))
        assertFalse(smil.contains("image.jpg"))
    }

    @Test
    fun sendReq_fourArgJpegStillUsesJpegAndImageJpg() {
        // Backward compatibility: the existing four-argument call must keep the
        // current JPEG PDU (and compile after the signature gain default args).
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte(), 0x00, 0x01)
        val wire = MmsWire.sendReq("Tjpeg", listOf("+15550001111"), "hi", jpeg)
        val patched = wire.copyOf().also { it[1] = 0x84.toByte() }
        val r = MmsWire.received(patched)
        val image = r.parts.first { it.type == "image/jpeg" }
        assertEquals("image.jpg", image.name)
        assertArrayEquals(jpeg, image.data)
        val smil = r.parts.first { it.type == "application/smil" }.data.toString(Charsets.UTF_8)
        assertTrue(smil.contains("<img src=\"image.jpg\""))
    }

    @Test
    fun sendReq_textOnlyHasNoImagePart() {
        val wire = MmsWire.sendReq("Ttext", listOf("+15550001111"), "hello", null)
        val patched = wire.copyOf().also { it[1] = 0x84.toByte() }
        val r = MmsWire.received(patched)
        assertTrue(r.parts.none { it.type.startsWith("image/") })
        val smil = r.parts.first { it.type == "application/smil" }.data.toString(Charsets.UTF_8)
        assertFalse(smil.contains("<img"))
    }
}