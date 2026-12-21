package org.evensteven.phone.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** #845: WAV duration parsing and the generated one-shot silence file. */
class LabWavTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun wav(file: File, rate: Int, channels: Int, ms: Int): File {
        val blockAlign = channels * 2
        val data = ByteArray(rate * blockAlign * ms / 1000)
        file.writeBytes(LabWav.wavHeader(data.size, rate, channels, 16) + data)
        return file
    }

    @Test
    fun `duration comes from the fmt byte rate and data size`() {
        val file = wav(tmp.newFile("one-second.wav"), rate = 8000, channels = 1, ms = 1000)
        assertEquals(1000L, LabWav.durationMs(file))
    }

    @Test
    fun `stereo 16k duration is still exact`() {
        val file = wav(tmp.newFile("stereo.wav"), rate = 16000, channels = 2, ms = 250)
        assertEquals(250L, LabWav.durationMs(file))
    }

    @Test
    fun `non-wav content has no duration`() {
        val file = tmp.newFile("source.bin").apply { writeText("not a wav") }
        assertNull(LabWav.durationMs(file))
    }

    @Test
    fun `generated silence is a readable short wav`() {
        val filesDir = tmp.newFolder("files")
        val silence = LabWav.ensureSilence(filesDir)
        assertTrue(silence.isFile)
        assertTrue(silence.canonicalPath.startsWith(filesDir.canonicalPath))
        assertEquals(160L, LabWav.durationMs(silence))
        // Second call reuses the file instead of rewriting it.
        val stamp = silence.lastModified()
        assertEquals(silence, LabWav.ensureSilence(filesDir))
        assertEquals(stamp, silence.lastModified())
    }

    @Test
    fun `header is the canonical 44 byte pcm shape`() {
        val header = LabWav.wavHeader(dataSize = 320, rate = 8000, channels = 1, bits = 16)
        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
    }
}
