package org.evensteven.phone.service.npucaption

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The licence assets the screens open offline (#834). NVIDIA's licence text
 * (`nvidia-open-model-2025-10-24.txt`) is copied from
 * https://www.nvidia.com/en-us/agreements/enterprise-software/nvidia-open-model-license/
 * (never write licence text from memory). The EN packs refuse selection while
 * it is missing.
 */
class NpuLicenceAssetsTest {

    private fun asset(name: String): File = listOf(
        File("src/main/assets/licenses/$name"),
        File("app/src/main/assets/licenses/$name"),
    ).first { it.exists() }

    @Test
    fun nemotron35_licenceAndNoticeAssetsPresent() {
        assertTrue(asset("OPENMDW-1.1.txt").isFile)
        assertTrue(asset("nemotron-NOTICE.txt").isFile)
    }

    @Test
    fun selectedPack_shipsItsLicenceAndNotice() {
        val licence = NpuModelPacks.selected().licence
        assertTrue(licence.assetPath, asset(licence.assetPath.substringAfterLast('/')).isFile)
        assertTrue(licence.noticeAsset, asset(licence.noticeAsset.substringAfterLast('/')).isFile)
    }

    @Test
    fun notices_present() {
        assertTrue(asset("nemotron-en-NOTICE.txt").isFile)
        assertTrue(asset("sherpa-onnx-APACHE-2.0.txt").isFile)
        assertTrue(asset("qnn-runtime-NOTICE.txt").isFile)
        // Linked into the sherpa-onnx library.
        assertTrue(asset("onnxruntime-MIT.txt").isFile)
    }

    @Test
    fun cpuPack_shipsTheNvidiaTextWithItsRedistributionNotice() {
        val licence = NpuModelPacks.CPU_EN.licence
        val text = asset(licence.assetPath.substringAfterLast('/')).readText()
        assertTrue(text.startsWith("NVIDIA Open Model License Agreement"))
        assertTrue(text.contains("Licensed by NVIDIA Corporation under the NVIDIA Open Model License"))
        assertTrue(text.contains("Version Release Date: October 24, 2025"))
    }

    @Test
    fun enPack_refusesSelectionWhileLicenceAssetMissing() {
        val root = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
        ).first { it.exists() }
        val asset = File(root, NpuModelPacks.EN_06B.licence.assetPath)
        if (asset.isFile) {
            assertTrue(NpuCaptionModel.selectableFromAssets(root, NpuModelPacks.EN_06B) != null)
        } else {
            assertTrue(NpuCaptionModel.selectableFromAssets(root, NpuModelPacks.EN_06B) == null)
        }
        assertTrue(NpuCaptionModel.selectableFromAssets(root, NpuModelPacks.NEMOTRON_35) != null)
    }
}
