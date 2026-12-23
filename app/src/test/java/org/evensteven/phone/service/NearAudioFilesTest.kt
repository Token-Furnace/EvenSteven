package org.evensteven.phone.service

import java.io.File
import java.io.IOException
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.NearWriteUp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NearAudioFilesTest {
    private val fixture = NearWriteUpFixture()

    @After
    fun tearDown() = fixture.close()

    private fun write(vararg seconds: Int): File = with(fixture) {
        savedCall(*seconds)
        audio().single()
    }

    /** Reads everything; the values of the seconds. */
    private fun read(file: File, closedProperly: Boolean = true): List<Int> =
        NearAudioFileReader(file, fixture.key!!, closedProperly).use { reader ->
            generateSequence { reader.next() }.filterIsInstance<NearAudioFrame.Audio>()
                .map { it.samples.first().toInt() }.toList()
        }

    private val frameBytes = NearAudioFormat.MAX_FRAME_BYTES
    private fun ByteArray.frame(i: Int) =
        copyOfRange(NearAudioFormat.HEADER_BYTES + i * frameBytes, NearAudioFormat.HEADER_BYTES + (i + 1) * frameBytes)
    private fun ByteArray.header() = copyOf(NearAudioFormat.HEADER_BYTES)
    private fun ByteArray.endFrame() = copyOfRange(size - NearAudioFormat.PREFIX_BYTES - NearAudioFormat.TAG_BYTES, size)

    @Test
    fun `audio comes back with its times and is not readable on disk`() {
        val file = write(1111, 2222, 3333)
        assertEquals(listOf(1111, 2222, 3333), read(file))
        val plain = ByteArray(64) { if (it % 2 == 0) (1111 and 0xFF).toByte() else (1111 shr 8).toByte() }
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(String(plain, Charsets.ISO_8859_1)))
    }

    @Test
    fun `a pause in the audio keeps the later times right`() = with(fixture) {
        val writer = files.open("call", CaptionDirection.NEAR)!!
        writer.append(0, ShortArray(1600) { 1 })
        writer.append(100, ShortArray(1600) { 1 })
        writer.append(9_000, ShortArray(1600) { 2 })
        writer.commit(addCall())
        NearAudioFileReader(audio().single(), key!!, true).use { reader ->
            val first = reader.next() as NearAudioFrame.Audio
            val second = reader.next() as NearAudioFrame.Audio
            assertEquals(listOf(0L, 3200L, 9_000L), listOf(first.tMs, first.samples.size.toLong(), second.tMs))
        }
    }

    @Test
    fun `every kind of tampering is noticed`() {
        val file = write(1, 2, 3)
        val good = file.readBytes()
        val other = with(fixture) {
            savedCall(7, 8, 9)
            audio().single { it != file }.readBytes()
        }
        fun ByteArray.flipped(at: Int) = copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
        val changed = mapOf(
            "bit in the salt" to good.flipped(10),
            "bit in a frame" to good.flipped(NearAudioFormat.HEADER_BYTES + frameBytes + 50),
            "frame type" to good.flipped(NearAudioFormat.HEADER_BYTES + 4),
            "reordered" to good.header() + good.frame(1) + good.frame(0) + good.frame(2) + good.endFrame(),
            "one dropped" to good.header() + good.frame(0) + good.frame(2) + good.endFrame(),
            "from another file" to good.header() + good.frame(0) + other.frame(1) + good.frame(2) + good.endFrame(),
            "end cut off" to good.copyOf(good.size - 21),
            "cut in a frame" to good.copyOf(good.size - 1000),
            "something added" to good + 1,
            "empty" to ByteArray(0),
        )
        changed.forEach { (what, bytes) ->
            file.writeBytes(bytes)
            assertThrows(what, IOException::class.java) { read(file) }
        }
    }

    @Test
    fun `an app kill loses only the last frame`() {
        val file = write(1, 2, 3)
        val good = file.readBytes()
        file.writeBytes(good.header() + good.frame(0) + good.frame(1) + good.frame(2).copyOf(5000))
        assertEquals(listOf(1, 2), read(file, closedProperly = false))
    }

    @Test
    fun `at the size cap the rest of the call is a gap`() = with(fixture) {
        maxBytes = NearAudioFormat.HEADER_BYTES + 2L * frameBytes + 100
        restart()
        val id = savedCall(1, 2, 3, 4, 5)
        assertTrue(audio().single().length() <= maxBytes)
        runner.run { false }
        assertEquals(listOf("NEAR 0 w1", "NEAR 1000 w2", "NEAR 2000 gap-5000"), lines(id))
        assertEquals(NearWriteUp.DONE, state(id))
    }

    @Test
    fun `the cap counts all files that wait`() = with(fixture) {
        maxBytes = 3L * frameBytes
        restart()
        savedCall(1, 2)
        assertNull(files.open("next", CaptionDirection.NEAR))
    }

    @Test
    fun `a phone that fills up during the call stops storing for good`() = with(fixture) {
        val writer = files.open("call", CaptionDirection.NEAR)!!
        writer.speak(1)
        free = 0
        writer.speak(2, fromMs = 1000)
        free = Long.MAX_VALUE
        writer.speak(3, fromMs = 2000)
        val id = addCall()
        writer.commit(id)
        runner.run { false }
        assertEquals(listOf("NEAR 0 w1", "NEAR 1000 gap-3000"), lines(id))
    }

    @Test
    fun `no space or no key means no recording`() = with(fixture) {
        free = 1000
        assertNull(files.open("call", CaptionDirection.NEAR))
        free = Long.MAX_VALUE
        key = null
        assertNull(files.open("call", CaptionDirection.NEAR))
        assertTrue(audio().isEmpty())
    }

    @Test
    fun `a lost key is only replaced when no audio waits for it`() = with(fixture) {
        val asked = mutableListOf<Boolean>()
        val files = NearAudioFiles(
            dir, { mayReplace -> asked += mayReplace; key }, queue, freeBytes = { free }, onQueued = {},
        )
        files.open("one", CaptionDirection.NEAR)!!.commit(addCall())
        savedCall(1)
        files.open("two", CaptionDirection.NEAR)
        files.read(queue.pending()!!.single())!!.close()
        assertEquals(listOf(true, false, false), asked)
    }

    @Test
    fun `discard deletes at once and later audio is ignored`() = with(fixture) {
        val writer = files.open("call", CaptionDirection.NEAR)!!
        writer.speak(1)
        writer.discard()
        writer.speak(2)
        writer.discard()
        assertTrue(audio().isEmpty())
        writer.commit(addCall())
        assertTrue(queue.pending()!!.isEmpty())
    }

    @Test
    fun `nothing said means nothing kept`() = with(fixture) {
        val id = addCall()
        files.open("call", CaptionDirection.NEAR)!!.commit(id)
        assertTrue(audio().isEmpty())
        assertEquals(NearWriteUp.NONE, state(id))
    }

    @Test
    fun `without a call row the audio is deleted`() = with(fixture) {
        val writer = files.open("call", CaptionDirection.NEAR)!!
        writer.speak(1)
        writer.commit(callRowId = 99)
        assertTrue(audio().isEmpty())
    }

    @Test
    fun `app start deletes audio of a killed call but never of a running one`() = with(fixture) {
        val killed = files.open("killed", CaptionDirection.NEAR)!!
        killed.speak(1)
        restart()
        assertTrue(audio().isEmpty())

        val running = files.open("running", CaptionDirection.NEAR)!!
        running.speak(1)
        files.sweep()
        assertEquals(1, audio().size)
        val id = addCall()
        running.commit(id)
        files.sweep()
        assertEquals(1, audio().size)
        assertEquals(NearWriteUp.PENDING, state(id))
        assertEquals(1, queued)
    }

    @Test
    fun `an unreadable history deletes nothing`() = with(fixture) {
        savedCall(1)
        historyReadable = false
        restart()
        assertEquals(1, audio().size)
    }

    @Test
    fun `a kill between the call row and the end of the drain keeps the audio`() = with(fixture) {
        val writer = files.open("call", CaptionDirection.NEAR)!!
        writer.speak(1, 2)
        val id = addCall()
        writer.bind(id)
        writer.append(2000, ShortArray(100))
        restart()
        assertTrue(runner.run { false })
        assertEquals(listOf("NEAR 0 w1", "NEAR 1000 w2", "NEAR 2000 gap-3000"), lines(id))
        assertEquals(NearWriteUp.DONE, state(id))
    }

    @Test
    fun `delete all also ends the recording of a running call`() = with(fixture) {
        savedCall(1)
        val writer = files.open("call", CaptionDirection.NEAR)
        assertNotNull(writer)
        files.deleteAll()
        writer!!.speak(1)
        assertTrue(audio().isEmpty())
    }

    @Test
    fun `a call deleted before its audio was closed keeps no audio`() = with(fixture) {
        val writer = files.open("call", CaptionDirection.NEAR)!!
        writer.speak(1)
        val id = addCall()
        writer.bind(id)
        deleteCall(id)
        files.sweep()
        writer.commit(id)
        assertTrue(audio().isEmpty())
    }
}
