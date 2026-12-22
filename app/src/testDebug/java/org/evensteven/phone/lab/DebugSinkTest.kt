package org.evensteven.phone.lab

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DebugSinkTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun clearPort() {
        DebugSinkPort.current = null
    }

    @Test
    fun `not offered without an engine or for a call the engine refuses`() {
        assertFalse(DebugSink.offered("a"))
        DebugSinkPort.current = FakePort(switchable = "a")
        assertTrue(DebugSink.offered("a"))
        assertFalse(DebugSink.offered("cell_1"))
    }

    @Test
    fun `config generates a readable tone and passes the lab gate`() {
        val config = DebugSink.config(tmp.root)
        assertEquals(3_000L, LabWav.durationMs(File(config.sourcePath)))
        val verdict = LabAudioGate.validate(
            debugBuild = true,
            filesDir = tmp.root,
            accounts = listOf(LabAccountRef(config.accountId, "x")),
            accountSelector = config.accountId,
            sourcePath = config.sourcePath,
            loop = config.loop,
            recordPath = config.recordPath,
        )
        assertEquals(LabAudioCommandResult.Accepted(config), verdict)
    }

    @Test
    fun `a pushed source is kept and a broken one is replaced`() {
        val source = File(tmp.root, "${LabWav.LAB_DIR}/${DebugSink.SOURCE_NAME}")
        source.parentFile!!.mkdirs()
        val pushed = LabWav.wavHeader(dataSize = 1600, rate = 8000, channels = 1, bits = 16) + ByteArray(1600)
        source.writeBytes(pushed)
        DebugSink.config(tmp.root)
        assertArrayEquals(pushed, source.readBytes())

        source.writeText("not a wav")
        DebugSink.config(tmp.root)
        assertEquals(3_000L, LabWav.durationMs(source))
    }

    @Test
    fun `leaving switches the call off the sink`() {
        val port = FakePort(switchable = "a")
        DebugSinkPort.current = port
        DebugSink.leave("a")
        assertEquals(listOf("off a"), port.log)
    }

    private class FakePort(private val switchable: String) : DebugSinkPort {
        val log = mutableListOf<String>()
        override fun canSwitch(callKey: String) = callKey == switchable
        override fun switchOn(callKey: String, config: LabAudioConfig) = log.add("on $callKey")
        override fun switchOff(callKey: String) = log.add("off $callKey")
    }
}
