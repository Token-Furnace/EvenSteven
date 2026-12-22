package org.evensteven.phone.network

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Issue #783 follow-up: node-state replacement must never clobber the old file on failure. */
class AtomicFileWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun writeAtomicallyCreatesThenReplaces() {
        val target = File(tmp.root, "tailscaled.state")
        assertTrue(AtomicFileWrite.writeAtomically(target, "first".toByteArray()))
        assertArrayEquals("first".toByteArray(), target.readBytes())

        assertTrue(AtomicFileWrite.writeAtomically(target, "second-version".toByteArray()))
        assertArrayEquals("second-version".toByteArray(), target.readBytes())
        assertFalse("temp file must not linger", File(tmp.root, "tailscaled.state.tmp").exists())
    }

    @Test
    fun writeAtomicallyFailureLeavesOldFileIntact() {
        val target = File(tmp.root, "tailscaled.state")
        target.writeBytes("old-state".toByteArray())
        // Block the temp path with a directory so the write fails before any rename.
        assertTrue(File(tmp.root, "tailscaled.state.tmp").mkdir())

        assertFalse(AtomicFileWrite.writeAtomically(target, "new-state".toByteArray()))
        assertArrayEquals("old-state".toByteArray(), target.readBytes())
    }

    @Test
    fun writeAtomicallyIntoMissingDirectoryCreatesIt() {
        val target = File(tmp.root, "tsnet-state/tailscaled.state")
        assertTrue(AtomicFileWrite.writeAtomically(target, "state".toByteArray()))
        assertEquals("state", target.readText())
    }
}
