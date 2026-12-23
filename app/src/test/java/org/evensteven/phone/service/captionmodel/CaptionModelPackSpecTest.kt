package org.evensteven.phone.service.captionmodel

import java.io.File
import org.evensteven.phone.service.CaptionModelPack
import org.evensteven.phone.service.moonshine.MoonshineModelManifest
import org.evensteven.phone.service.nemotron.NemotronModelFiles
import org.evensteven.phone.service.nemotron.NemotronModelManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Both packs through the one spec registry (#834): same code, different pinned files. */
class CaptionModelPackSpecTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `moonshine spec is the moonshine manifest in its historical directory`() {
        val spec = CaptionModelPacks.spec(CaptionModelPack.MOONSHINE)!!
        assertEquals("models/moonshine/${MoonshineModelManifest.MODEL_DIR_NAME}", spec.dirRelativePath)
        assertEquals(MoonshineModelManifest.BASE_URL, spec.baseUrl)
        assertEquals(MoonshineModelManifest.FILES, spec.files)
        assertEquals(MoonshineModelManifest.SIZES, spec.sizes)
        assertEquals(MoonshineModelManifest.SHA256, spec.sha256)
    }

    @Test
    fun `nemotron spec is the nemotron manifest under models plus its directory`() {
        val spec = CaptionModelPacks.spec(CaptionModelPack.NEMOTRON)!!
        assertEquals("models/${NemotronModelFiles.DIR_NAME}", spec.dirRelativePath)
        assertEquals(NemotronModelManifest.BASE_URL, spec.baseUrl)
        assertEquals(NemotronModelManifest.FILES, spec.files)
        assertEquals(NemotronModelManifest.SIZES, spec.sizes)
        assertEquals(NemotronModelManifest.SHA256, spec.sha256)
        assertEquals(682_215_474L, spec.totalBytes)
        assertEquals(682, spec.totalMb)
    }

    @Test
    fun `none has no spec and other maps between the two packs`() {
        assertNull(CaptionModelPacks.spec(CaptionModelPack.NONE))
        assertEquals(CaptionModelPack.MOONSHINE, CaptionModelPacks.other(CaptionModelPack.NEMOTRON))
        assertEquals(CaptionModelPack.NEMOTRON, CaptionModelPacks.other(CaptionModelPack.MOONSHINE))
        assertNull(CaptionModelPacks.other(CaptionModelPack.NONE))
    }

    @Test
    fun `nemotron pack with too little free space fails before any request`() {
        val spec = CaptionModelPacks.spec(CaptionModelPack.NEMOTRON)!!
        var opened = false
        val downloader = CaptionModelDownloader(
            open = { _, _ -> opened = true; throw AssertionError("must not open") },
            hashes = spec.sha256,
            sizes = spec.sizes,
            freeBytes = { 0L },
        )
        val outcome = downloader.download(File(tmp.root, "models/${NemotronModelFiles.DIR_NAME}"))
        assertEquals(CaptionModelDownloader.Outcome.Failed(CaptionModelDownloader.Reason.NO_SPACE), outcome)
        assertTrue(!opened)
    }
}
