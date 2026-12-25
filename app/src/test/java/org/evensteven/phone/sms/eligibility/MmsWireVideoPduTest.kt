package org.evensteven.phone.sms.eligibility

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1151: the SIM PDU must carry a picked video as its own part with the
 * picked content type (video/mp4) in the WSP text form, the real file name and
 * the exact bytes, and the SMIL must reference that name. Pictures and GIFs
 * keep their short codes.
 */
class MmsWireVideoPduTest {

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

    private val videoBytes = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x6D, 0x70, 0x34, 0x2E, 0x31)

    /** Same shape MmsWire.part() writes for a text-form content type: value length, media text, name. */
    private fun videoPartHeader(name: String, type: String = "video/mp4"): ByteArray {
        val value = (type + "\u0000").toByteArray() + byteArrayOf(0x85.toByte()) + name.toByteArray() + byteArrayOf(0)
        val h = B().len(value.size).bytes(value)
        return h.done()
    }

    private fun retrieveConfWithVideo(tid: String, video: ByteArray, name: String = "video.mp4"): ByteArray {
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
        val ph = videoPartHeader(name)
        w.uintvar(ph.size); w.uintvar(video.size); w.bytes(ph); w.bytes(video)
        return w.done()
    }

    private fun sendVideo(tid: String, to: List<String>, text: String?, video: ByteArray): ByteArray =
        MmsWire.sendReq(tid, to, text, video, "video/mp4", "video.mp4")

    private fun ByteArray.containsSequence(other: ByteArray): Boolean {
        if (other.size > size) return false
        outer@ for (i in 0..size - other.size) {
            for (j in other.indices) if (this[i + j] != other[j]) continue@outer
            return true
        }
        return false
    }

    @Test
    fun decoderAlreadyReadsAVideoPartWrittenInTheTextForm() {
        val r = MmsWire.received(retrieveConfWithVideo("tx-video-1", videoBytes))
        assertEquals("tx-video-1", r.transactionId)
        assertEquals("+15550001111", r.from)
        assertEquals(listOf("+15552223333"), r.to)
        assertEquals(1, r.parts.size)
        assertEquals("video/mp4", r.parts.single().type)
        assertEquals("video.mp4", r.parts.single().name)
        assertArrayEquals(videoBytes, r.parts.single().data)
    }

    @Test
    fun sendReq_videoKeepsVideoTypeNameAndBytesAndTheSmilName() {
        val wire = sendVideo("Tvideo", listOf("+15550001111"), "see it", videoBytes)
        val patched = wire.copyOf().also { it[1] = 0x84.toByte() } // decode as M-Retrieve.conf
        val r = MmsWire.received(patched)

        val video = r.parts.first { it.type == "video/mp4" }
        assertEquals("video.mp4", video.name)
        assertArrayEquals(videoBytes, video.data)

        val smil = r.parts.first { it.type == "application/smil" }.data.toString(Charsets.UTF_8)
        assertTrue("SMIL must reference video.mp4: $smil", smil.contains("<img src=\"video.mp4\""))
        assertFalse("SMIL must not reference image.jpg for this part: $smil", smil.contains("image.jpg"))

        // The content type travels as the NUL-terminated text form, with the name parameter.
        val bare = ("video/mp4\u0000").toByteArray() + byteArrayOf(0x85.toByte()) + "video.mp4\u0000".toByteArray()
        val inner = byteArrayOf(bare.size.toByte()) + bare
        assertTrue(
            "wire must contain the text-form video/mp4 part header",
            wire.containsSequence(inner) || wire.containsSequence(bare),
        )
    }

    @Test
    fun sendReq_videoWithTextKeepsTextAndVideoAndBothSmilSources() {
        val wire = sendVideo("Tvideo2", listOf("+15550001111"), "look at this", videoBytes)
        val patched = wire.copyOf().also { it[1] = 0x84.toByte() }
        val r = MmsWire.received(patched)

        assertEquals("look at this", r.parts.first { it.type == "text/plain" }.text)
        val video = r.parts.first { it.type == "video/mp4" }
        assertEquals("video.mp4", video.name)
        assertArrayEquals(videoBytes, video.data)

        val smil = r.parts.first { it.type == "application/smil" }.data.toString(Charsets.UTF_8)
        assertTrue(smil.contains("<img src=\"video.mp4\""))
        assertTrue(smil.contains("<text src=\"text.txt\""))
        assertFalse(smil.contains("image.jpg"))
    }

    @Test
    fun sendReq_withoutVideoHasNoVideoPart() {
        val wire = MmsWire.sendReq("Ttext", listOf("+15550001111"), "hello", null)
        val patched = wire.copyOf().also { it[1] = 0x84.toByte() }
        val r = MmsWire.received(patched)
        assertTrue(r.parts.none { it.type.startsWith("video/") })
        val smil = r.parts.first { it.type == "application/smil" }.data.toString(Charsets.UTF_8)
        assertFalse(smil.contains("<img"))
    }

    @Test
    fun fileNameOfNamesVideoPartsVideoExtAndKeepsImages() {
        assertEquals("image.jpg", MmsWire.fileNameOf("image/jpeg"))
        assertEquals("image.gif", MmsWire.fileNameOf("image/gif"))
        assertEquals("video.mp4", MmsWire.fileNameOf("video/mp4"))
        assertEquals("video.quicktime", MmsWire.fileNameOf("video/quicktime"))
    }

    @Test
    fun partTypeBytesKeepsShortCodesForKnownImagesAndTextFormForVideo() {
        assertArrayEquals(byteArrayOf(0x9E.toByte()), MmsWire.partTypeBytes("image/jpeg"))
        assertArrayEquals(byteArrayOf(0x9D.toByte()), MmsWire.partTypeBytes("image/gif"))
        assertArrayEquals(("video/mp4\u0000").toByteArray(), MmsWire.partTypeBytes("video/mp4"))
    }
}
