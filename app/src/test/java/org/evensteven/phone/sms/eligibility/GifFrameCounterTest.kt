package org.evensteven.phone.sms.eligibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Frame-count helper self-checks. The fixture GIFs are structural: the counter
 * must count image descriptors / graphic control extensions without decoding
 * pixels (JVM tests have no working Android BitmapFactory/ImageDecoder).
 */
class GifFrameCounterTest {

    private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** The well-known 43-byte 1x1 GIF89a (one GCE, one image descriptor). */
    private val knownOnePixelGif = hex(
        "4749463839610100010080000000000000000021f9040100000000" +
            "2c00000000010001000002024401003b"
    )

    @Test
    fun countsTheKnownOnePixelGifAsOneFrameAndOneGce() {
        val c = GifFrameCounter.count(knownOnePixelGif)
        assertEquals(1, c.frames)
        assertEquals(1, c.graphicControlExtensions)
        assertEquals(knownOnePixelGif.size, 43)
    }

    @Test
    fun countsTenGeneratedFrames() {
        val gif = GifFrameCounter.fixture(10)
        val c = GifFrameCounter.count(gif)
        assertEquals(10, c.frames)
        assertEquals(10, c.graphicControlExtensions)
    }

    @Test
    fun countsTwoFrameAndOneFrameBoundaries() {
        assertEquals(2, GifFrameCounter.frameCount(GifFrameCounter.fixture(2)))
        assertEquals(1, GifFrameCounter.frameCount(GifFrameCounter.fixture(1)))
        assertEquals(0, GifFrameCounter.frameCount(GifFrameCounter.fixture(0)))
    }

    @Test
    fun gif87aWithoutGceStillCountsFrames() {
        val c = GifFrameCounter.count(GifFrameCounter.fixture(1, header = "GIF87a", withGce = false))
        assertEquals(1, c.frames)
        assertEquals(0, c.graphicControlExtensions)
    }

    @Test
    fun skipsCommentExtensionsWithoutChangingTheCount() {
        val withComment = GifFrameCounter.fixture(2, comment = true)
        val c = GifFrameCounter.count(withComment)
        assertEquals(2, c.frames)
        assertEquals(2, c.graphicControlExtensions)
    }

    @Test
    fun truncatedInputIsRejected() {
        assertThrows(GifFrameCounter.BadGif::class.java) {
            GifFrameCounter.count(knownOnePixelGif.copyOf(knownOnePixelGif.size - 1)) // drop trailer
        }
        assertThrows(GifFrameCounter.BadGif::class.java) {
            GifFrameCounter.count(knownOnePixelGif.copyOf(20)) // cut inside the first frame
        }
    }

    @Test
    fun nonGifInputIsRejected() {
        assertThrows(GifFrameCounter.BadGif::class.java) {
            GifFrameCounter.count(hex("4e4f5441474946")) // "NOTAGIF"
        }
        assertThrows(GifFrameCounter.BadGif::class.java) {
            GifFrameCounter.count(byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61)) // header only, no LSD
        }
    }

    @Test
    fun generatedFixturesAreSelfConsistent() {
        // The fixture must itself parse to the requested count; this catches a
        // broken builder before a test blames the counter.
        for (n in listOf(0, 1, 2, 3, 10, 25)) {
            assertEquals("fixture($n)", n, GifFrameCounter.frameCount(GifFrameCounter.fixture(n)))
        }
    }
}