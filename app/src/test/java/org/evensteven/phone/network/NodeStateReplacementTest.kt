package org.evensteven.phone.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Issue #783 follow-up: the order of a node-state restore, and that every failure puts the
 * phone back on its old Tailscale identity with the node started again. Invented data only.
 */
class NodeStateReplacementTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val file get() = File(tmp.root, "tailscaled.state")
    private val steps = mutableListOf<String>()

    /** Records each step together with what the state file held at that moment. */
    private fun step(name: String) {
        steps += "$name:" + if (file.isFile) file.readText() else "none"
    }

    private fun run(stopped: Boolean = true, applySettings: () -> String = { "summary" }): String =
        NodeStateReplacement.run(
            file = file,
            bytes = "new".toByteArray(),
            stop = { step("stop"); stopped },
            applySettings = { step("apply"); applySettings() },
            onApplied = { step("applied") },
            start = { step("start") },
        )

    @Test
    fun successRunsStopWriteApplyAppliedStartInOrder() {
        file.writeText("old")
        assertEquals("summary", run())
        assertEquals(listOf("stop:old", "apply:new", "applied:new", "start:new"), steps)
        assertEquals("new", file.readText())
    }

    @Test
    fun successWithoutAnOldFile() {
        assertEquals("summary", run())
        assertEquals(listOf("stop:none", "apply:new", "applied:new", "start:new"), steps)
    }

    @Test
    fun nodeThatDoesNotStopKeepsTheOldFileAndSettings() {
        file.writeText("old")
        assertThrows(NodeStateWriteException::class.java) { run(stopped = false) }
        assertEquals(listOf("stop:old", "start:old"), steps)
        assertEquals("old", file.readText())
    }

    @Test
    fun failedWriteKeepsTheOldFileAndSettings() {
        file.writeText("old")
        // A non-empty directory on the temp path makes the write fail.
        assertTrue(File(tmp.root, "${file.name}.tmp/blocker").mkdirs())
        assertThrows(NodeStateWriteException::class.java) { run() }
        assertEquals(listOf("stop:old", "start:old"), steps)
        assertEquals("old", file.readText())
    }

    @Test
    fun failedSettingsPutTheOldFileBackBeforeStarting() {
        file.writeText("old")
        val failure = IllegalStateException("settings refused")
        val thrown = assertThrows(IllegalStateException::class.java) { run { throw failure } }
        assertSame(failure, thrown)
        assertEquals(listOf("stop:old", "apply:new", "start:old"), steps)
        assertEquals("old", file.readText())
    }

    @Test
    fun failedSettingsRemoveTheNewFileWhenThereWasNoOldOne() {
        val failure = IllegalStateException("settings refused")
        val thrown = assertThrows(IllegalStateException::class.java) { run { throw failure } }
        assertSame(failure, thrown)
        assertEquals(listOf("stop:none", "apply:new", "start:none"), steps)
        assertFalse(file.exists())
    }

    @Test
    fun noCopyOfThePreviousStateIsLeftBehind() {
        file.writeText("old")
        run()
        assertEquals(listOf("tailscaled.state"), tmp.root.list()!!.toList())
        assertThrows(IllegalStateException::class.java) { run { error("settings") } }
        assertEquals("new", file.readText())
        assertEquals(listOf("tailscaled.state"), tmp.root.list()!!.toList())
    }
}
