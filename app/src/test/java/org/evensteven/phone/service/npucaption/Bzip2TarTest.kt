package org.evensteven.phone.service.npucaption

import java.io.File
import java.io.FileInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** The streaming bzip2 decoder and tar reader against small embedded archives. */
class Bzip2TarTest {

    private fun resource(name: String): File = listOf(
        File("src/test/resources/npucaption/$name"),
        File("app/src/test/resources/npucaption/$name"),
    ).first { it.exists() }

    private fun decode(name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        FileInputStream(resource(name)).use { input ->
            Bzip2InputStream(input).use { dec ->
                val buf = ByteArray(4096)
                while (true) {
                    val n = dec.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        return out.toByteArray()
    }

    @Test
    fun validArchive_decodesToTar_andListsPinnedEntries() {
        val tar = decode("valid.tar.bz2")
        val reader = TarReader(java.io.ByteArrayInputStream(tar))
        val names = mutableListOf<String>()
        while (true) {
            val entry = reader.nextEntry() ?: break
            names += entry.name
            reader.skipRemaining()
        }
        assertEquals(setOf("decoder.bin", "encoder.bin", "joiner.bin", "tokens.txt"), names.toSet())
    }

    /** Runs of 0xff, 0x00 and others of every length class, over several blocks: the real model is full of them. */
    @Test
    fun runsOfEveryByteKind_decodeExactly() {
        val out = decode("runs-ff.bz2")
        assertEquals(1656024, out.size)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(out)
        assertEquals("c4a3b11ce7605503692307d0e3c1edf74324ca1ddedaf4597c111d3b775177fc", sha.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun corruptArchive_failsWithException() {
        try {
            decode("corrupt.tar.bz2")
            fail("corrupt archive must throw")
        } catch (_: Exception) {
        }
    }

    @Test
    fun truncatedArchive_failsWithException() {
        try {
            decode("truncated.tar.bz2")
            fail("truncated archive must throw")
        } catch (_: Exception) {
        }
    }

    @Test
    fun traversalEntry_safePathRefuses() {
        val tar = decode("traversal.tar.bz2")
        val reader = TarReader(java.io.ByteArrayInputStream(tar))
        var refused = false
        while (true) {
            val entry = reader.nextEntry() ?: break
            if (entry.safePath() == null) refused = true
            reader.skipRemaining()
        }
        assertEquals(true, refused)
    }

    @Test
    fun sizeMismatch_entrySizeReported() {
        val tar = decode("sizewrong.tar.bz2")
        val reader = TarReader(java.io.ByteArrayInputStream(tar))
        val entry = reader.nextEntry()!!
        assertEquals("decoder.bin", entry.name)
        assertEquals(5001L, entry.size)
    }

    @Test
    fun tarChecksumCorrupt_fails() {
        val bytes = resource("valid.tar").readBytes()
        bytes[100] = (bytes[100].toInt() xor 0xff).toByte()
        try {
            val reader = TarReader(java.io.ByteArrayInputStream(bytes))
            reader.nextEntry()
            fail("bad checksum must throw")
        } catch (_: Exception) {
        }
    }
}
