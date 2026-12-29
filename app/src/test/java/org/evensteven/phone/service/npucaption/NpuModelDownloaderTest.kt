package org.evensteven.phone.service.npucaption

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The archive download/resume/unpack of the NPU caption model, against a fake server. */
class NpuModelDownloaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun resource(name: String): File = listOf(
        File("src/test/resources/npucaption/$name"),
        File("app/src/test/resources/npucaption/$name"),
    ).first { it.exists() }

    private val archiveBytes = resource("valid.tar.bz2").readBytes()
    private val archiveSha = sha(archiveBytes)
    private val entrySha = entryHashes()

    private fun entryHashes(): Map<String, String> {
        val tar = resource("valid.tar").readBytes()
        val reader = TarReader(ByteArrayInputStream(tar))
        val out = mutableMapOf<String, String>()
        while (true) {
            val entry = reader.nextEntry() ?: break
            val buf = ByteArrayOutputStream()
            reader.copyTo(buf)
            out[entry.name] = sha(buf.toByteArray())
            reader.skipRemaining()
        }
        return out
    }

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun pack(): NpuModelPack {
        val base = NpuModelPacks.EN_06B
        val files = listOf(
            NpuModelFile("decoder.bin", 5000, entrySha["decoder.bin"]!!),
            NpuModelFile("encoder.bin", 30000, entrySha["encoder.bin"]!!),
            NpuModelFile("joiner.bin", 700, entrySha["joiner.bin"]!!),
            NpuModelFile("tokens.txt", 12, entrySha["tokens.txt"]!!),
        )
        return base.copy(
            url = "https://fake.test/archive.tar.bz2",
            archiveBytes = archiveBytes.size.toLong(),
            archiveSha256 = archiveSha,
            files = files,
            storedBytes = files.sumOf { it.bytes },
        )
    }

    private fun server(ignoreRange: Boolean = false, bytes: ByteArray = archiveBytes) =
        NpuModelDownloader.Open { offset ->
            val slice = if (ignoreRange) bytes else bytes.copyOfRange(offset.toInt(), bytes.size)
            NpuModelDownloader.Body(ByteArrayInputStream(slice), offset > 0L && !ignoreRange)
        }

    @Test
    fun placeholder_failsWhileSelectedPackUnfilled() {
        val selected = NpuModelPacks.selected()
        assertFalse(
            "the selected pack address must be filled before release",
            selected.url.contains("ADDRESS_REMOVED"),
        )
    }

    @Test
    fun download_unpacksPinnedFilesIntoDir() {
        val root = tmp.root
        val dir = File(root, "models/npu")
        val archive = File(root, "archive.tar.bz2")
        val outcome = NpuModelDownloader(server(), pack()).download(archive, dir)
        assertTrue(outcome is NpuModelDownloader.Outcome.Ready)
        assertTrue(File(dir, "decoder.bin").isFile)
        assertTrue(File(dir, "encoder.bin").isFile)
        assertTrue(File(dir, "tokens.txt").isFile)
        assertFalse(archive.exists())
        assertTrue(NpuModelDownloader.staged(dir, pack()))
    }

    @Test
    fun freshInstall_noModelsFolderYet_downloads() {
        // The real free-space question: a missing folder answers 0 bytes.
        val models = File(tmp.root, "files/models")
        val outcome = NpuModelDownloader(server(), pack())
            .download(File(models, "archive.tar.bz2"), File(models, "npu"))
        assertEquals(NpuModelDownloader.Outcome.Ready, outcome)
    }

    @Test
    fun folderCannotBeMade_isAStorageFault() {
        val file = File(tmp.root, "files").apply { writeText("not a folder") }
        val outcome = NpuModelDownloader(server(), pack())
            .download(File(file, "models/archive.tar.bz2"), File(file, "models/npu"))
        assertEquals(NpuModelDownloader.Outcome.Failed(NpuModelDownloader.Reason.STORAGE), outcome)
    }

    @Test
    fun failedWriteWhileUnpacking_isNotCalledACorruptArchive() {
        for ((left, reason) in listOf(
            0L to NpuModelDownloader.Reason.NO_SPACE,
            5_000_000_000L to NpuModelDownloader.Reason.STORAGE,
        )) {
            val dir = File(tmp.root, "models-$left/npu")
            val archive = File(tmp.root, "archive-$left.tar.bz2")
            var free = 5_000_000_000L
            val outcome = NpuModelDownloader(
                server(),
                pack(),
                freeBytes = { free },
                create = {
                    object : java.io.OutputStream() {
                        override fun write(b: Int) {
                            free = left
                            throw java.io.IOException("write failed")
                        }
                    }
                },
            ).download(archive, dir)
            assertEquals(NpuModelDownloader.Outcome.Failed(reason), outcome)
            assertFalse(dir.exists())
            assertTrue("the checked archive is kept for the next try", archive.isFile)
        }
    }

    @Test
    fun resume_continuesPartialArchive() {
        val root = tmp.root
        val dir = File(root, "models/npu")
        val archive = File(root, "archive.tar.bz2")
        val part = File(root, "archive.tar.bz2.part")
        part.writeBytes(archiveBytes.copyOfRange(0, archiveBytes.size / 2))
        val outcome = NpuModelDownloader(server(), pack()).download(archive, dir)
        assertTrue(outcome is NpuModelDownloader.Outcome.Ready)
    }

    @Test
    fun corruptArchiveHash_fails() {
        val root = tmp.root
        val dir = File(root, "models/npu")
        val archive = File(root, "archive.tar.bz2")
        val bad = pack().copy(archiveSha256 = "0".repeat(64))
        val outcome = NpuModelDownloader(server(), bad).download(archive, dir)
        assertTrue(outcome is NpuModelDownloader.Outcome.Failed)
        assertFalse(File(dir, "decoder.bin").exists())
    }

    @Test
    fun traversalEntry_refused() {
        val root = tmp.root
        val dir = File(root, "models/npu")
        val archive = File(root, "archive.tar.bz2")
        val bytes = resource("traversal.tar.bz2").readBytes()
        val p = pack().copy(archiveBytes = bytes.size.toLong(), archiveSha256 = sha(bytes))
        val outcome = NpuModelDownloader(server(bytes = bytes), p).download(archive, dir)
        assertTrue(outcome is NpuModelDownloader.Outcome.Failed)
    }

    @Test
    fun wrongFileHash_fails() {
        val root = tmp.root
        val dir = File(root, "models/npu")
        val archive = File(root, "archive.tar.bz2")
        val bytes = resource("sizewrong.tar.bz2").readBytes()
        val p = pack().copy(archiveBytes = bytes.size.toLong(), archiveSha256 = sha(bytes))
        val outcome = NpuModelDownloader(server(bytes = bytes), p).download(archive, dir)
        assertTrue(outcome is NpuModelDownloader.Outcome.Failed)
        assertFalse(File(dir, "decoder.bin").exists())
    }

    @Test
    fun inCallLease_refusesDownload() {
        NpuCaptionInUse.acquire("en-06b")
        try {
            val root = tmp.root
            val dir = File(root, "models/npu")
            val archive = File(root, "archive.tar.bz2")
            val outcome = NpuModelDownloader(server(), pack()).download(archive, dir)
            assertTrue(outcome is NpuModelDownloader.Outcome.Failed)
        } finally {
            NpuCaptionInUse.release("en-06b")
        }
    }

    @Test
    fun publishedLayout_oneFolderAroundTheFiles_isUnpackedFlat() {
        val bytes = resource("published-layout.tar.bz2").readBytes()
        val dir = File(tmp.root, "models/npu")
        val pack = pack().copy(archiveBytes = bytes.size.toLong(), archiveSha256 = sha(bytes))
        val outcome = NpuModelDownloader(server(bytes = bytes), pack).download(File(tmp.root, "a.tar.bz2"), dir)
        assertEquals(NpuModelDownloader.Outcome.Ready, outcome)
        assertEquals(
            setOf("decoder.bin", "encoder.bin", "joiner.bin", "tokens.txt", ".staged"),
            dir.list().orEmpty().toSet(),
        )
    }

    /** Runs only where the real archive was put next to the project; it is far too big for the repository. */
    @Test
    fun realArchive_ofTheSelectedPack_isUnpacked() {
        val real = listOf(File("npulab/model.tar.bz2"), File("../npulab/model.tar.bz2")).firstOrNull { it.isFile }
        assumeTrue("real archive not here", real != null)
        val pack = NpuModelPacks.selected()
        val copy = File(tmp.root, "model.tar.bz2").apply { real!!.copyTo(this) }
        val neverAsked = NpuModelDownloader.Open { error("the archive is complete, nothing to download") }
        val outcome = NpuModelDownloader(neverAsked, pack).download(copy, File(tmp.root, "models/npu"))
        assertEquals(NpuModelDownloader.Outcome.Ready, outcome)
    }

    @Test
    fun callStartingWhileUnpacking_keepsItsModelFiles() {
        val root = tmp.root
        val dir = File(root, "models/npu").apply { mkdirs() }
        val old = File(dir, "encoder.bin").apply { writeText("in use") }
        val archive = File(root, "archive.tar.bz2")
        var asked = 0
        // The last question before the files are swapped comes from the unpack loop.
        val callStarts = { if (archive.isFile && ++asked == 2) NpuCaptionInUse.acquire("en-06b"); false }
        try {
            val outcome = NpuModelDownloader(server(), pack()).download(archive, dir, isCancelled = callStarts)
            assertEquals(NpuModelDownloader.Outcome.Failed(NpuModelDownloader.Reason.IN_CALL), outcome)
            assertEquals("in use", old.readText())
        } finally {
            NpuCaptionInUse.release("en-06b")
        }
    }

    @Test
    fun withoutAcceptance_needsAcceptancePackRefuses() {
        val root = tmp.root
        val dir = File(root, "models/npu")
        val archive = File(root, "archive.tar.bz2")
        val outcome = NpuModelDownloader(server(), pack(), accepted = false).download(archive, dir)
        assertTrue(outcome is NpuModelDownloader.Outcome.Failed)
    }

    @Test
    fun openLicencePack_downloadsWithoutAcceptanceRecord() {
        val root = tmp.root
        val dir = File(root, "models/npu35")
        val archive = File(root, "archive35.tar.bz2")
        val pack35 = NpuModelPacks.NEMOTRON_35.copy(
            url = "https://fake.test/archive.tar.bz2",
            archiveBytes = archiveBytes.size.toLong(),
            archiveSha256 = archiveSha,
            files = pack().files,
            storedBytes = pack().storedBytes,
        )
        val outcome = NpuModelDownloader(server(), pack35, accepted = false).download(archive, dir)
        assertTrue(outcome is NpuModelDownloader.Outcome.Ready)
        assertTrue(NpuModelDownloader.staged(dir, pack35))
    }

    @Test
    fun cancel_downloadsNothing() {
        val root = tmp.root
        val dir = File(root, "models/npu")
        val archive = File(root, "archive.tar.bz2")
        var cancelled = false
        val outcome = NpuModelDownloader(server(), pack()).download(archive, dir, isCancelled = { cancelled = true; true })
        assertTrue(outcome is NpuModelDownloader.Outcome.Cancelled)
        assertFalse(NpuModelDownloader.staged(dir, pack()))
    }

    @Test
    fun neededSpace_captionPackAbout1_1Gb_parakeetAbout0_3Gb() {
        val caption = NpuModelDownloader.neededSpace(NpuModelPacks.NEMOTRON_35)
        assertTrue("caption pack needs about 1.1 GB, was $caption",
            caption in 1_090_000_000L..1_140_000_000L)
        val cpu = NpuModelPacks.parakeetCpu()!!
        val voice = NpuModelDownloader.neededSpace(cpu)
        assertTrue("voicemail model needs about 0.3 GB, was $voice",
            voice in 250_000_000L..320_000_000L)
        assertTrue("voicemail model needs far less than a caption pack", voice < caption)
    }

    private fun freeSpaceTest(pack: NpuModelPack, under: Boolean) {
        val root = tmp.root
        val dir = File(root, "models/npu")
        val archive = File(root, "archive.tar.bz2")
        val needed = NpuModelDownloader.neededSpace(pack)
        // The archive is never fetched: the server refuses, so only the free-space check matters.
        val never = NpuModelDownloader.Open { throw IOException("no download happens") }
        val free = if (under) needed - 1 else needed + 1
        val outcome = NpuModelDownloader(never, pack, freeBytes = { free }).download(archive, dir)
        if (under) {
            assertEquals(NpuModelDownloader.Outcome.Failed(NpuModelDownloader.Reason.NO_SPACE), outcome)
        } else {
            // Just over: the space check passes, so the failure (a refused download) is not NO_SPACE.
            assertFalse(outcome is NpuModelDownloader.Outcome.Failed &&
                (outcome as NpuModelDownloader.Outcome.Failed).reason == NpuModelDownloader.Reason.NO_SPACE)
        }
    }

    @Test
    fun freeSpace_captionPack_justUnder_refused() {
        freeSpaceTest(NpuModelPacks.NEMOTRON_35, under = true)
    }

    @Test
    fun freeSpace_captionPack_justOver_notRefusedForSpace() {
        freeSpaceTest(NpuModelPacks.NEMOTRON_35, under = false)
    }

    @Test
    fun freeSpace_parakeetCpu_justUnder_refused() {
        freeSpaceTest(NpuModelPacks.parakeetCpu()!!, under = true)
    }

    @Test
    fun freeSpace_parakeetCpu_justOver_notRefusedForSpace() {
        freeSpaceTest(NpuModelPacks.parakeetCpu()!!, under = false)
    }
}
