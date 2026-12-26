package org.evensteven.phone.service.npucaption

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Test

/** After a fresh install or cleared app data the model folder does not exist yet. */
class NpuFreshInstallDownloadTest {

    @Test
    fun theDownloadReachesTheNetwork() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeFalse("app data must be cleared first", File(context.filesDir, "models").exists())
        val pack = NpuCaptionModel.selected()
        val outcome = NpuModelDownloader(open = { throw IOException("no network in this test") }, pack = pack)
            .download(NpuCaptionModel.archiveFile(context, pack), NpuCaptionModel.modelDir(context, pack))
        assertEquals(NpuModelDownloader.Outcome.Failed(NpuModelDownloader.Reason.NETWORK), outcome)
    }
}
