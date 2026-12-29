package org.evensteven.phone.service.npucaption

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.npucaption.NpuModelProvisioner.State
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NpuModelProvisionerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val pack = NpuModelPacks.selected()

    @After
    fun reset() = NpuModelProvisioner.resetForTest()

    @Test
    fun withoutASupportedNpu_nothingIsDownloaded() {
        assertFalse(LiveCaptionsSupport.supported())
        // A context without anything behind it: any use of it would throw.
        NpuModelProvisioner.start(ContextWrapper(null), pack.id)
        assertEquals(State.Idle, NpuModelProvisioner.state.value)
    }

    @Test
    fun remove_leavesNoFileBehind() {
        val models = tmp.newFolder("models")
        val dir = File(models, "npu").apply { mkdirs() }
        File(dir, "encoder.bin").writeText("model")
        val archive = File(models, ".npu-archive-${pack.id}.tar.bz2").apply { writeText("archive") }
        File(models, archive.name + ".part").writeText("partly downloaded")
        File(models, ".npu-stage-${pack.id}").apply { mkdirs() }

        NpuModelProvisioner.deleteFiles(dir, archive, pack)

        assertEquals(emptyList<String>(), models.list().orEmpty().toList())
    }

    @Test
    fun removingOnePack_keepsTheStateOfTheOther() {
        assertEquals(State.Ready("a"), NpuModelProvisioner.afterRemoval(State.Ready("a"), "b"))
        assertEquals(State.Idle, NpuModelProvisioner.afterRemoval(State.Ready("a"), "a"))
        assertEquals(State.Idle, NpuModelProvisioner.afterRemoval(State.Running("a", 1, 2), "a"))
        assertEquals(
            State.Failed("a", NpuModelDownloader.Reason.NETWORK),
            NpuModelProvisioner.afterRemoval(State.Failed("a", NpuModelDownloader.Reason.NETWORK), "b"),
        )
    }

    @Test
    fun runningState_readyingDistinguishesDownloadFromUnpackPhase() {
        // Planner #834: after 100% download the verify/unpack phase keeps Running
        // but flips to readying=true so the UI can swap the progress text.
        val downloading = State.Running("a", 50L, 100L)
        val readying = State.Running("a", 100L, 100L, readying = true)

        assertFalse(downloading.readying)
        assertTrue(readying.readying)
        assertEquals(100L, readying.doneBytes)
        assertEquals(100L, readying.totalBytes)

        // Phase transition ends in a terminal state (Ready/Failed), not Running.
        val terminal: List<State> = listOf(State.Ready("a"), State.Failed("a", NpuModelDownloader.Reason.CORRUPT))
        assertFalse(terminal.any { it is State.Running })
    }

    private fun parakeet(): NpuModelPack = NpuModelPacks.parakeetCpu()!!

    private fun modelDir(root: File, pack: NpuModelPack) = File(root, "files/models/${pack.dirName}")
    private fun archiveFile(root: File, pack: NpuModelPack) =
        File(root, "files/models/.npu-archive-${pack.id}.tar.bz2")
    private fun partFile(root: File, pack: NpuModelPack) = File(archiveFile(root, pack).path + ".part")
    private fun stageDir(root: File, pack: NpuModelPack) =
        File(root, "files/models/.npu-stage-${pack.id}")
    private fun packLeftovers(root: File, pack: NpuModelPack): Boolean =
        listOf(modelDir(root, pack), archiveFile(root, pack), partFile(root, pack), stageDir(root, pack))
            .any { it.exists() }

    /** A context whose files live under [root], enough for model dirs and the acceptance store. */
    private class TestContext(private val root: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files")
        override fun getNoBackupFilesDir(): File = File(root, "no_backup")
        override fun getPackageName(): String = "org.evensteven.phone.test"
    }

    @Test
    fun discard_nothingRunning_removesNow() {
        val root = tmp.root
        val ctx = TestContext(root)
        val pack = parakeet()
        val dir = modelDir(root, pack); dir.mkdirs()
        File(dir, "model.int8.onnx").writeText("model")
        val archive = archiveFile(root, pack); archive.writeText("archive")
        NpuModelProvisioner.resetForTest()
        val before = NpuModelProvisioner.removals.value
        assertTrue(NpuModelProvisioner.discard(ctx, pack.id))
        assertFalse(dir.exists())
        assertFalse(archive.exists())
        assertFalse(NpuModelProvisioner.removalPending(pack.id))
        assertEquals(before + 1, NpuModelProvisioner.removals.value)
        assertEquals(State.Idle, NpuModelProvisioner.state.value)
    }

    @Test
    fun discard_duringOwnDownload_removesWhenDownloadEnds() {
        val root = tmp.root
        val ctx = TestContext(root)
        val pack = parakeet()
        val dir = modelDir(root, pack); dir.mkdirs()
        File(dir, "model.int8.onnx").writeText("model")
        val archive = archiveFile(root, pack); archive.writeText("archive")
        NpuModelProvisioner.resetForTest()
        NpuModelProvisioner.setRunning(pack.id)
        val before = NpuModelProvisioner.removals.value
        assertTrue(NpuModelProvisioner.discard(ctx, pack.id))
        // Not removed yet: remembered, and only this pack's download is cancelled.
        assertTrue(dir.exists())
        assertTrue(archive.exists())
        assertTrue(NpuModelProvisioner.removalPending(pack.id))
        // The download thread has ended: the remembered removal happens now.
        NpuModelProvisioner.downloadEnded(ctx)
        assertFalse(dir.exists())
        assertFalse(archive.exists())
        assertFalse(NpuModelProvisioner.removalPending(pack.id))
        assertEquals(before + 1, NpuModelProvisioner.removals.value)
    }

    @Test
    fun discard_duringAnotherPackDownload_otherDownloadUntouched() {
        val root = tmp.root
        val ctx = TestContext(root)
        val parakeet = parakeet()
        val nemotron = NpuModelPacks.selected()
        val dir = modelDir(root, parakeet); dir.mkdirs()
        File(dir, "model.int8.onnx").writeText("model")
        NpuModelProvisioner.resetForTest()
        NpuModelProvisioner.setRunning(nemotron.id) // another pack is downloading
        assertTrue(NpuModelProvisioner.discard(ctx, parakeet.id))
        // Parakeet is not removed, only remembered; nemotron's download is not cancelled.
        assertTrue(dir.exists())
        assertTrue(NpuModelProvisioner.removalPending(parakeet.id))
        assertEquals(
            State.Running(nemotron.id, 0L, nemotron.archiveBytes),
            NpuModelProvisioner.state.value,
        )
        NpuModelProvisioner.downloadEnded(ctx)
        assertFalse(dir.exists())
        assertFalse(NpuModelProvisioner.removalPending(parakeet.id))
    }

    @Test
    fun discard_underLease_removesAfterRelease() {
        val root = tmp.root
        val ctx = TestContext(root)
        val pack = parakeet()
        val dir = modelDir(root, pack); dir.mkdirs()
        File(dir, "model.int8.onnx").writeText("model")
        val archive = archiveFile(root, pack); archive.writeText("archive")
        NpuModelProvisioner.resetForTest()
        NpuCaptionInUse.acquire(pack.id)
        try {
            assertTrue(NpuModelProvisioner.discard(ctx, pack.id))
            // Refused while a call leases the model: the removal is remembered, not done.
            assertTrue(dir.exists())
            assertTrue(archive.exists())
            assertTrue(NpuModelProvisioner.removalPending(pack.id))
        } finally {
            NpuCaptionInUse.release(pack.id)
        }
        // The last release triggers the remembered removal.
        assertFalse(dir.exists())
        assertFalse(archive.exists())
        assertFalse(NpuModelProvisioner.removalPending(pack.id))
    }

    @Test
    fun discard_thenFreshStart_rememberedRemovalVoided() {
        val root = tmp.root
        val ctx = TestContext(root)
        val pack = parakeet()
        val dir = modelDir(root, pack); dir.mkdirs()
        File(dir, "model.int8.onnx").writeText("model")
        NpuModelProvisioner.resetForTest()
        NpuModelProvisioner.setRunning(pack.id)
        assertTrue(NpuModelProvisioner.discard(ctx, pack.id))
        assertTrue(NpuModelProvisioner.removalPending(pack.id))
        // Voicemail turned on again: a fresh start of the same pack voids the remembered removal.
        NpuModelProvisioner.started(pack.id)
        assertFalse(NpuModelProvisioner.removalPending(pack.id))
        // The remembered removal must no longer happen.
        NpuModelProvisioner.downloadEnded(ctx)
        assertTrue(dir.exists())
        assertFalse(NpuModelProvisioner.removalPending(pack.id))
    }

    @Test
    fun sweepLeftovers_withLeftover_removesIt() {
        val root = tmp.root
        val ctx = TestContext(root)
        val pack = parakeet()
        val dir = modelDir(root, pack); dir.mkdirs()
        File(dir, "model.int8.onnx").writeText("model")
        val archive = archiveFile(root, pack); archive.writeText("archive")
        partFile(root, pack).writeText("partly downloaded")
        stageDir(root, pack).mkdirs()
        NpuModelProvisioner.resetForTest()
        val before = NpuModelProvisioner.removals.value
        assertTrue(NpuModelProvisioner.sweepLeftovers(ctx, pack.id))
        assertFalse(packLeftovers(root, pack))
        assertEquals(before + 1, NpuModelProvisioner.removals.value)
    }

    @Test
    fun sweepLeftovers_withoutLeftover_doesNothing() {
        val root = tmp.root
        val ctx = TestContext(root)
        val pack = parakeet()
        NpuModelProvisioner.resetForTest()
        val before = NpuModelProvisioner.removals.value
        assertFalse(NpuModelProvisioner.sweepLeftovers(ctx, pack.id))
        assertFalse(packLeftovers(root, pack))
        // No licence record change, no removals change.
        assertEquals(before, NpuModelProvisioner.removals.value)
        assertEquals(State.Idle, NpuModelProvisioner.state.value)
    }
}
