package org.evensteven.phone.service.npu

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pinned model-file sizes and directory of the lab NPU service (#834). */
class NpuModelFilesTest {

    private fun filesWith(overrideName: String? = null, overrideBytes: Long? = null, skip: String? = null): NpuModelFiles {
        val root = Files.createTempDirectory("npu-models").toFile()
        val files = NpuModelFiles(root)
        files.dir.mkdirs()
        for (file in NpuModelFiles.FILES) {
            if (file.name == skip) continue
            val size = if (file.name == overrideName) overrideBytes ?: file.bytes else file.bytes
            RandomAccessFile(File(files.dir, file.name), "rw").use { it.setLength(size) }
        }
        return files
    }

    @Test
    fun exactPinnedSizesArePresentInThePinnedDirectory() {
        val root = Files.createTempDirectory("npu-models").toFile()
        val files = NpuModelFiles(root)
        assertEquals(File(root, "models/nemotron-npu-1120"), files.dir)
        assertEquals("nemotron-npu-1120", NpuModelFiles.DIR_NAME)
        assertTrue(filesWith().present())
    }

    @Test
    fun oneByteShortEncoderIsRefused() {
        val encoder = NpuModelFiles.FILES.first { it.name == NpuModelFiles.ENCODER_BIN }
        assertFalse(filesWith(encoder.name, encoder.bytes - 1).present())
    }

    @Test
    fun aMissingFileIsRefused() {
        assertFalse(filesWith(skip = NpuModelFiles.TOKENS).present())
    }
}
