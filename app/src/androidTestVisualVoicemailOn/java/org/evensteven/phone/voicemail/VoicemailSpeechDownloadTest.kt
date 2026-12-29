package org.evensteven.phone.voicemail

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.evensteven.phone.service.npucaption.NpuCaptionInUse
import org.evensteven.phone.service.npucaption.NpuCaptionModel
import org.evensteven.phone.service.npucaption.NpuCpuAbility
import org.evensteven.phone.service.npucaption.NpuModelDownloader
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.evensteven.phone.service.npucaption.NpuModelProvisioner
import org.evensteven.phone.service.npucaption.NpuModelProvisioner.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The voicemail speech model from its real address (104 MB), and that turning voicemail off leaves
 * nothing of it. Only with `-e realSpeechDownload true`.
 */
@RunWith(AndroidJUnit4::class)
class VoicemailSpeechDownloadTest {
    @get:Rule val rig = VoicemailRig()

    private val pack = NpuModelPacks.PARAKEET_CPU

    @Before
    fun onlyWhenAsked() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realSpeechDownload") == "true")
        assumeTrue(NpuCpuAbility.cheapFacts(rig.context))
    }

    @Test
    fun turnedOffDuringTheDownload_nothingStays() {
        rig.ready()
        NpuModelProvisioner.start(rig.context, pack.id)
        await("the download is under way") { (NpuModelProvisioner.state.value as? State.Running)?.let { it.doneBytes > 1_000_000 } == true }
        rig.voicemail.forget(rig.state.subscriptionId)
        await("nothing stays") { NpuModelProvisioner.state.value == State.Idle && leftovers().isEmpty() }
        assertStaysEmpty()
    }

    @Test
    fun downloadedModelIsWhole_andGoesOnceItIsNoLongerInUse() {
        rig.ready()
        NpuModelProvisioner.start(rig.context, pack.id)
        await("the model is ready") { NpuModelProvisioner.state.value.let { it is State.Ready || it is State.Failed } }
        assertEquals(State.Ready(pack.id), NpuModelProvisioner.state.value)
        assertTrue(NpuModelDownloader.staged(NpuCaptionModel.modelDir(rig.context, pack), pack))

        NpuCaptionInUse.acquire(pack.id)
        try {
            rig.voicemail.forget(rig.state.subscriptionId)
            rig.drain()
            assertTrue("in use, so it is still there", leftovers().isNotEmpty())
        } finally {
            NpuCaptionInUse.release(pack.id)
        }
        await("nothing stays") { leftovers().isEmpty() }
        assertStaysEmpty()
    }

    private fun leftovers(): List<File> {
        val dir = NpuCaptionModel.modelDir(rig.context, pack)
        return dir.parentFile?.listFiles().orEmpty().filter { it == dir || pack.id in it.name }
    }

    private fun assertStaysEmpty() {
        Thread.sleep(3_000)
        assertEquals(emptyList<File>(), leftovers())
    }

    private fun await(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 180_000
        while (!condition()) {
            assertTrue("waited in vain: $what, ${NpuModelProvisioner.state.value}", System.currentTimeMillis() < end)
            Thread.sleep(50)
        }
    }
}
