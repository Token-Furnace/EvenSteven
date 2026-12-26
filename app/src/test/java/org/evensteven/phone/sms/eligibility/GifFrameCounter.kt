package org.evensteven.phone.sms.eligibility

/**
 * Pure-Kotlin GIF frame counter for JVM unit tests.
 *
 * Android's ImageDecoder/BitmapFactory are not usable in a plain JVM test (no
 * Robolectric harness in this source set), so frame counts must not go through
 * them. This parser walks the GIF87a/GIF89a block structure and counts image
 * descriptors (0x2C, one per frame) and graphic control extensions
 * (0x21 0xF9, one per frame in typical animated GIFs). It does not decode
 * pixels or LZW data, so it is fast and allocation-light.
 *
 * Self-checks (see GifFrameCounterTest):
 *  - the 43-byte 1x1 GIF below is 1 frame / 1 GCE;
 *  - a generated 10-frame file is 10 frames / 10 GCEs;
 *  - GIF87a without a GCE is 1 frame / 0 GCEs;
 *  - a comment extension is skipped without changing the count.
 */
object GifFrameCounter {
    class BadGif(message: String) : IllegalArgumentException(message)

    data class Counts(val frames: Int, val graphicControlExtensions: Int)

    fun count(gif: ByteArray): Counts {
        var p = 0

        fun need(n: Int) {
            if (n < 0 || p + n > gif.size) throw BadGif("truncated at offset $p (need $n, size ${gif.size})")
        }

        fun u16(): Int {
            need(2)
            val v = (gif[p].toInt() and 0xFF) or ((gif[p + 1].toInt() and 0xFF) shl 8)
            p += 2
            return v
        }

        fun subBlocks() {
            while (true) {
                need(1)
                val n = gif[p].toInt() and 0xFF
                p += 1
                if (n == 0) return
                p += n
            }
        }

        need(6)
        val header = String(gif, 0, 6, Charsets.US_ASCII)
        if (header != "GIF87a" && header != "GIF89a") throw BadGif("not a GIF (header '$header')")
        p = 6
        u16(); u16() // logical screen width/height
        val packed = gif[p].toInt() and 0xFF
        p += 3 // packed, background color index, pixel aspect ratio
        if (packed and 0x80 != 0) p += 3 * (2 shl (packed and 0x07)) // global color table

        var frames = 0
        var gce = 0
        while (p < gif.size) {
            need(1)
            when (gif[p].toInt() and 0xFF) {
                0x3B -> { p += 1; return Counts(frames, gce) } // trailer
                0x21 -> { // extension group
                    p += 1
                    need(1)
                    val label = gif[p].toInt() and 0xFF
                    p += 1
                    if (label == 0xF9) gce += 1 // graphic control extension
                    subBlocks()
                }
                0x2C -> { // image descriptor: one frame
                    frames += 1
                    p += 10 // 0x2C + left, top, width, height, packed
                    val packed2 = gif[p - 1].toInt() and 0xFF
                    if (packed2 and 0x80 != 0) p += 3 * (2 shl (packed2 and 0x07))
                    p += 1 // LZW minimum code size
                    subBlocks()
                }
                else -> throw BadGif("unexpected block 0x%02X at offset %d".format(gif[p].toInt() and 0xFF, p))
            }
        }
        throw BadGif("missing trailer (0x3B)")
    }

    fun frameCount(gif: ByteArray): Int = count(gif).frames

    /**
     * Test fixture builder: a structurally valid animated GIF with [frameCount]
     * 1x1 frames. The image data is not a real LZW stream (the counter does not
     * decode it); use it for structure/frame-count assertions only.
     */
    fun fixture(
        frameCount: Int,
        header: String = "GIF89a",
        withGce: Boolean = true,
        comment: Boolean = false,
    ): ByteArray {
        require(frameCount >= 0) { "frameCount must be >= 0" }
        val out = java.io.ByteArrayOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        // Logical screen descriptor 1x1, global color table flag, 2 entries.
        out.write(byteArrayOf(1, 0, 1, 0, 0x80.toByte(), 0, 0))
        out.write(byteArrayOf(0, 0, 0, 255.toByte(), 255.toByte(), 255.toByte())) // black, white
        if (comment) {
            out.write(byteArrayOf(0x21, 0xFE.toByte(), 0x04))
            out.write("note".toByteArray(Charsets.US_ASCII))
            out.write(0x00)
        }
        repeat(frameCount) {
            if (withGce) out.write(byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0x01, 0x00, 0x00, 0x00, 0x00))
            out.write(0x2C) // image descriptor
            out.write(byteArrayOf(0, 0, 0, 0, 1, 0, 1, 0, 0)) // left, top, w, h, packed (no LCT)
            out.write(0x02) // LZW minimum code size
            out.write(byteArrayOf(0x02, 0x44, 0x01, 0x00)) // 2-byte data sub-block + terminator
        }
        out.write(0x3B) // trailer
        return out.toByteArray()
    }
}