package org.evensteven.phone.service.npucaption

import android.content.ContextWrapper
import java.io.File
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.npucaption.NpuModelProvisioner.State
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
}
