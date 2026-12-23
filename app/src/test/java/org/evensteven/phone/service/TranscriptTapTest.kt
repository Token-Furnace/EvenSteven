package org.evensteven.phone.service

import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.PcmTapDirection.FAR
import org.evensteven.phone.sip.PcmTapDirection.NEAR
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * NPU-transcript spike: fake PCM frames through the tap sink above the port.
 * Disabled = no files and no storage I/O; enabled = one WAV per direction with
 * the direction label, closed (header patched) on call end.
 */
class TranscriptTapTest {

    private fun tap(dir: File, enabled: Boolean): TranscriptTap =
        TranscriptTap(dir, enabled = { enabled })

    @Test
    fun disabled_leavesNoFilesAndNoStorageIo() {
        val dir = File.createTempFile("tap", "disabled").apply { delete(); mkdir() }
        try {
            val sink = tap(dir, enabled = false)
            sink.tapStarted("callOne")
            sink.onChunk(chunk("callOne", NEAR, shortArrayOf(1, 2, 3)))
            sink.onChunk(chunk("callOne", FAR, shortArrayOf(4, 5)))
            sink.tapStopped("callOne")
            assertTrue("disabled tap must not create files", dir.listFiles().orEmpty().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun enabled_writesTwoWavsWithDirectionLabels() {
        val dir = File.createTempFile("tap", "enabled").apply { delete(); mkdir() }
        try {
            val sink = tap(dir, enabled = true)
            sink.tapStarted("callOne")
            val near = shortArrayOf(1000, 2000, 3000)
            val far = shortArrayOf(-1000, -2000)
            sink.onChunk(chunk("callOne", NEAR, near))
            sink.onChunk(chunk("callOne", FAR, far))
            sink.tapStopped("callOne")

            val nearFile = File(dir, "callOne-near.wav")
            val farFile = File(dir, "callOne-far.wav")
            assertTrue("near WAV missing", nearFile.exists())
            assertTrue("far WAV missing", farFile.exists())
            assertEquals(2, dir.listFiles().orEmpty().size)

            assertWav(nearFile, near)
            assertWav(farFile, far)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun framesBeforeTapStartedAreDropped() {
        val dir = File.createTempFile("tap", "early").apply { delete(); mkdir() }
        try {
            val sink = tap(dir, enabled = true)
            sink.onChunk(chunk("callOne", NEAR, shortArrayOf(7, 8)))
            assertTrue("unstarted call must not create files", dir.listFiles().orEmpty().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun stopOnEndClosesWavHeadersAndDropsLaterFrames() {
        val dir = File.createTempFile("tap", "close").apply { delete(); mkdir() }
        try {
            val sink = tap(dir, enabled = true)
            sink.tapStarted("callTwo")
            val samples = shortArrayOf(11, 22, 33, 44)
            sink.onChunk(chunk("callTwo", NEAR, samples))
            sink.tapStopped("callTwo")

            val file = File(dir, "callTwo-near.wav")
            assertTrue(file.exists())
            val bytes = file.readBytes()
            // RIFF size patched: file length - 8 == stored riff size field.
            val riffSize = ByteBuffer.wrap(bytes, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            assertEquals(bytes.size - 8, riffSize)
            val dataSize = ByteBuffer.wrap(bytes, 40, 4).order(ByteOrder.LITTLE_ENDIAN).int
            assertEquals(samples.size * 2, dataSize)
            assertEquals(bytes.size - 44, dataSize)

            // Frames after the end must not reopen or extend the file.
            sink.onChunk(chunk("callTwo", NEAR, shortArrayOf(99)))
            assertEquals(bytes.size, file.readBytes().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun filenamesCarryCallTokenAndDirectionWithoutNumbers() {
        val dir = File.createTempFile("tap", "name").apply { delete(); mkdir() }
        try {
            val sink = tap(dir, enabled = true)
            sink.tapStarted("cal l-123/../x@y")
            sink.onChunk(chunk("cal l-123/../x@y", NEAR, shortArrayOf(1)))
            sink.onChunk(chunk("cal l-123/../x@y", FAR, shortArrayOf(2)))
            sink.tapStopped("cal l-123/../x@y")
            val names = dir.listFiles().orEmpty().map { it.name }.sorted()
            assertEquals(listOf("call-xy-far.wav", "call-xy-near.wav"), names)
            names.forEach { name ->
                assertTrue("no digits in $name", name.none { it.isDigit() })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private var seq = 0L
    private fun chunk(callKey: String, direction: PcmTapDirection, samples: ShortArray): PcmChunk =
        PcmChunk(
            callKey = callKey,
            direction = direction,
            generation = 1L,
            startSeq = seq.also { seq += samples.size },
            samples = samples,
            capturedAtMs = 0L,
        )

    private fun assertWav(file: File, samples: ShortArray) {
        val bytes = file.readBytes()
        assertEquals("RIFF", bytes.slice(0..3).toByteArray().decodeToString())
        assertEquals("WAVE", bytes.slice(8..11).toByteArray().decodeToString())
        val audioFormat = ByteBuffer.wrap(bytes, 20, 2).order(ByteOrder.LITTLE_ENDIAN).short
        assertEquals(1, audioFormat.toInt())
        val channels = ByteBuffer.wrap(bytes, 22, 2).order(ByteOrder.LITTLE_ENDIAN).short
        assertEquals(1, channels.toInt())
        val sampleRate = ByteBuffer.wrap(bytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(16000, sampleRate)
        val bits = ByteBuffer.wrap(bytes, 34, 2).order(ByteOrder.LITTLE_ENDIAN).short
        assertEquals(16, bits.toInt())
        val dataSize = ByteBuffer.wrap(bytes, 40, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(samples.size * 2, dataSize)
        val decoded = ShortArray(samples.size)
        ByteBuffer.wrap(bytes, 44, dataSize).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(decoded)
        assertArrayEquals(samples, decoded)
    }
}
