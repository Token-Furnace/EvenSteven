package org.evensteven.phone.network

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Issue #783 follow-up: node-state replacement must never clobber the old file on failure. */
class AtomicFileWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val target get() = File(tmp.root, "tailscaled.state")

    private fun permissions(file: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))

    @Test
    fun createsThenReplacesAndLeavesNoTempFile() {
        assertTrue(AtomicFileWrite.writeAtomically(target, "first".toByteArray()))
        assertArrayEquals("first".toByteArray(), target.readBytes())

        assertTrue(AtomicFileWrite.writeAtomically(target, "second-version".toByteArray()))
        assertArrayEquals("second-version".toByteArray(), target.readBytes())
        assertEquals(listOf(target.name), tmp.root.list()!!.toList())
    }

    @Test
    fun resultIsReadableByTheOwnerOnly() {
        assertTrue(AtomicFileWrite.writeAtomically(target, "state".toByteArray()))
        assertEquals("rw-------", permissions(target))
    }

    @Test
    fun replacingAWorldReadableFileTightensIt() {
        target.writeText("old")
        Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        assertTrue(AtomicFileWrite.writeAtomically(target, "state".toByteArray()))
        assertEquals("rw-------", permissions(target))
    }

    @Test
    fun failedTempWriteLeavesOldFileIntact() {
        target.writeText("old-state")
        // A non-empty directory on the temp path: it can be neither opened nor cleared away.
        assertTrue(File(tmp.root, "${target.name}.tmp/blocker").mkdirs())

        assertFalse(AtomicFileWrite.writeAtomically(target, "new-state".toByteArray()))
        assertEquals("old-state", target.readText())
    }

    @Test
    fun failedRenameLeavesTargetIntactAndNoTempFile() {
        // A non-empty directory in the target's place makes the final rename fail.
        assertTrue(target.mkdir())
        val inside = File(target, "keep").apply { writeText("old") }

        assertFalse(AtomicFileWrite.writeAtomically(target, "new-state".toByteArray()))
        assertEquals("old", inside.readText())
        assertEquals(listOf(target.name), tmp.root.list()!!.toList())
    }

    @Test
    fun missingDirectoryIsCreated() {
        val nested = File(tmp.root, "tsnet-state/tailscaled.state")
        assertTrue(AtomicFileWrite.writeAtomically(nested, "state".toByteArray()))
        assertEquals("state", nested.readText())
    }
}
