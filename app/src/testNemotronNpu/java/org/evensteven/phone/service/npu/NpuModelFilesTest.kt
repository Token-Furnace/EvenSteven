package org.evensteven.phone.service.npu

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pinned model-file sizes and directory of the NPU captions service (#834). */
class NpuModelFilesTest {

    private fun filesWith(
        overrideName: String? = null,
        overrideBytes: Long? = null,
        skip: String? = null,
        marker: String? = NpuModelPacks.selected().id,
    ): NpuModelFiles {
        val root = Files.createTempDirectory("npu-models").toFile()
        val files = NpuModelFiles(root)
        files.dir.mkdirs()
        for (file in NpuModelFiles.FILES) {
            if (file.name == skip) continue
            val size = if (file.name == overrideName) overrideBytes ?: file.bytes else file.bytes
            RandomAccessFile(File(files.dir, file.name), "rw").use { it.setLength(size) }
        }
        if (marker != null) File(files.dir, ".staged").writeText(marker)
        return files
    }

    @Test
    fun exactPinnedSizesArePresentInThePinnedDirectory() {
        val root = Files.createTempDirectory("npu-models").toFile()
        val files = NpuModelFiles(root)
        assertEquals(File(root, "models/nemotron35-npu-1120"), files.dir)
        assertEquals("nemotron35-npu-1120", NpuModelFiles.DIR_NAME)
        assertTrue(filesWith().present())
    }

    @Test
    fun oneByteShortEncoderIsRefused() {
        val encoder = NpuModelFiles.FILES.first { it.name == NpuModelFiles.ENCODER_BIN }
        assertFalse(filesWith(encoder.name, encoder.bytes - 1).present())
    }

    /** S25, 2026-12-25: files copied by hand passed here and then failed in the :npu process. */
    @Test
    fun completeFilesWithoutTheMarkerAreRefusedBeforeTheNpuProcessStarts() {
        assertFalse(filesWith(marker = null).present())
        assertFalse(filesWith(marker = NpuModelPacks.selected().id + "\n").present())
    }

    @Test
    fun aMissingFileIsRefused() {
        assertFalse(filesWith(skip = NpuModelFiles.TOKENS).present())
    }

    @Test
    fun packIsTheOnlySourceOfNamesSizesAndDirectory() {
        val pack = NpuModelPacks.selected()
        assertEquals(pack.dirName, NpuModelFiles.DIR_NAME)
        assertEquals(
            pack.files.map { NpuModelFiles.ModelFile(it.name, it.bytes) },
            NpuModelFiles.FILES,
        )
        val row = NpuChipModels.forSocModel("SM8750")
        assertEquals(pack.chip, row?.socModel)
        assertEquals(pack.dirName, row?.dirName)
        assertEquals(
            pack.files.map { NpuModelFiles.ModelFile(it.name, it.bytes) },
            row?.modelFiles,
        )
    }
}
