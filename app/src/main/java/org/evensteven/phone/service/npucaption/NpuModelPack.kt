package org.evensteven.phone.service.npucaption

import android.os.Build

/**
 * The NPU caption model packs (#834). THE MODEL MUST BE SWAPPABLE: the packs
 * are a table below, one constant ([SELECTED_PACK_ID]) picks the pack the app
 * downloads, and swapping means editing this table and the licence assets it
 * points at - nothing else. Both packs target the same chip, so the chip
 * table ([NpuChips]) stays one entry.
 *
 * Pack EN 0.6B carries NVIDIA's Open Model License (needsAcceptance = true):
 * selecting it shows the NVIDIA terms screen first, and the acceptance record
 * gates the downloader and [NpuCaptionModel.mayLoad]. Pack Nemotron 3.5 is
 * OpenMDW-1.1 (needsAcceptance = false): the existing captions consent plus
 * size, attribution and a licence link, no tick box.
 */
/**
 * What runs the model. [QNN] is the Qualcomm NPU, [CPU] the phone's processor.
 * [NNAPI] is the seam for Android's accelerator interface; no pack uses it and
 * the engine refuses it until one is proven on a phone.
 */
enum class CaptionBackend { QNN, CPU, NNAPI }

data class NpuModelPack(
    val id: String,
    val displayName: String,
    val chip: String,
    val url: String,
    val archiveBytes: Long,
    val archiveSha256: String,
    val files: List<NpuModelFile>,
    val storedBytes: Long,
    val dirName: String,
    val language: String?,
    val licence: ModelLicence,
    val backend: CaptionBackend = CaptionBackend.QNN,
) {
    /** Space the unpacked model takes on the phone. */
    val totalMb: Int get() = (storedBytes / 1_000_000L).toInt()

    /** What is fetched over the network: the packed archive, smaller than [totalMb]. */
    val downloadMb: Int get() = (archiveBytes / 1_000_000L).toInt()
}

/** One pinned file of a pack: unpacked only under [NpuModelPack.dirName]. */
data class NpuModelFile(
    val name: String,
    val bytes: Long,
    val sha256: String,
)

data class ModelLicence(
    val id: String,
    val version: String,
    val assetPath: String,
    val noticeAsset: String,
    val needsAcceptance: Boolean,
)

/** Chip table: one entry today, add rows here (chip name -> pack id). */
data class NpuChip(val chip: String, val packId: String)

object NpuChips {
    val SUPPORTED = listOf(NpuChip("SM8750", NpuModelPacks.SELECTED_PACK_ID))
}

object NpuModelPacks {
    const val SELECTED_PACK_ID = "nemotron-35"

    val NEMOTRON_35 = NpuModelPack(
        id = "nemotron-35",
        displayName = "Nemotron 3.5",
        chip = "SM8750",
        url = NEMOTRON_35_ARCHIVE_URL,
        archiveBytes = 443068258,
        archiveSha256 = "ecb219a8289258d62907dbd941f904afb4857c1f51603955a9568759021f8001",
        files = listOf(
            NpuModelFile("decoder.bin", 29978624, "4c97678937969d5347b1a1b861c27bc6cde3a0e9b76221c011b6ec19a5fbb72b"),
            NpuModelFile("encoder.bin", 610848768, "11f3295bc29b773c63085520f5a2159372b4c0b94ad41931d9b04f7606d3f514"),
            NpuModelFile("joiner.bin", 9732096, "8232c88b1817ffa352a69efcdfbd494b229ffddbc6edd95dcf7e9929859f27a9"),
            NpuModelFile("tokens.txt", 131440, "729cc103155bafa785f9cd45746cd41cabe97eab7182fc04d594129587958f8a"),
        ),
        storedBytes = 29978624 + 610848768 + 9732096 + 131440,
        dirName = "nemotron35-npu-1120",
        // Language given to Nemotron 3.5; null lets the model detect it. On
        // the S25's NPU both made 38 errors in 806 English words (#834).
        language = "en",
        licence = ModelLicence(
            id = "OpenMDW-1.1",
            version = "1.1",
            assetPath = "licenses/OPENMDW-1.1.txt",
            noticeAsset = "licenses/nemotron-NOTICE.txt",
            needsAcceptance = false,
        ),
    )

    val EN_06B = NpuModelPack(
        id = "en-06b",
        displayName = "Nemotron Speech Streaming EN 0.6B",
        chip = "SM8750",
        url = EN_ARCHIVE_URL,
        archiveBytes = 424601441,
        archiveSha256 = "39d936383c0802c770ba1ffa7c60711376853d7110b158fd3ed10234cd84871c",
        files = listOf(
            NpuModelFile("decoder.bin", 14540800, "71435c6b2a452283a05de1689963dd245a0fa636ea639a4a8f27677d2e1e3b5c"),
            NpuModelFile("encoder.bin", 607068160, "3367c6cb4f5f1d7045838be5d0b3460104f84410c194752f0be744cd5e85033c"),
            NpuModelFile("joiner.bin", 1826816, "afdc76e6a3d543542a1dd5753942c377978e0f2c2907a22b0d9d0300de32d3c2"),
            NpuModelFile("tokens.txt", 8952, "dc0b4584ab2e4ddbf888425c076c61b736e7356a015250db7d307e6f1a8188ff"),
        ),
        storedBytes = 14540800 + 607068160 + 1826816 + 8952,
        dirName = "nemotron-npu-1120",
        language = "en",
        licence = ModelLicence(
            id = "NVIDIA Open Model License",
            version = "2025-10-24",
            assetPath = "licenses/nvidia-open-model-2025-10-24.txt",
            noticeAsset = "licenses/nemotron-en-NOTICE.txt",
            needsAcceptance = true,
        ),
    )

    /**
     * The CPU pack (#834): Nemotron 3.5 like [NEMOTRON_35], int8 ONNX with the
     * 1120 ms chunk, for phones without a supported NPU. Not the EN 0.6B
     * model: its licence makes the user cover NVIDIA's costs without a limit.
     */
    val CPU_35 = NpuModelPack(
        id = "nemotron-35-cpu",
        displayName = NEMOTRON_35.displayName,
        chip = "any",
        url = CPU_35_ARCHIVE_URL,
        archiveBytes = 475276334,
        archiveSha256 = "adbdd5e9fef87300c37cebfcfc4f1ebe56845c860c8a760af0a1dd65ce9beed3",
        files = listOf(
            NpuModelFile("decoder.int8.onnx", 14978075, "19f9c98fc6d0a2c33a65a43b36fdb2e914c26c0aa9764be3aebc502a1e982fb0"),
            NpuModelFile("encoder.int8.onnx", 657601521, "2fff2166acaa535bd969fb223c1f0783d71029f143cb298bc54c2afe85abf772"),
            NpuModelFile("joiner.int8.onnx", 9504438, "4101c7c679a0bc30483794b27a059e34e79232aa2068d78d51231a22c8b0d7ce"),
            NpuModelFile("tokens.txt", 131440, "729cc103155bafa785f9cd45746cd41cabe97eab7182fc04d594129587958f8a"),
        ),
        storedBytes = 14978075L + 657601521 + 9504438 + 131440,
        dirName = "nemotron35-cpu-1120",
        language = NEMOTRON_35.language,
        licence = NEMOTRON_35.licence,
        backend = CaptionBackend.CPU,
    )

    val ALL = listOf(NEMOTRON_35, EN_06B, CPU_35)

    /** The pack of this phone, see the rule below. The same answer in the `:npu` process. */
    fun selected(): NpuModelPack = selected(
        deviceSoc(),
        // The engine library exists for 64-bit ARM only.
        CpuCaptions.ENABLED && CpuCaptions.nativeArm64(),
    )

    /**
     * A chip in [NpuChips] takes its NPU pack. Any other known chip takes the
     * CPU pack when the CPU route is switched on. Otherwise (chip unknown, or
     * route off) the default NPU pack, which such a phone is never offered.
     */
    fun selected(soc: String?, cpuEnabled: Boolean): NpuModelPack =
        soc?.let { forChip(it) }
            ?: CPU_35.takeIf { cpuEnabled && !soc.isNullOrBlank() }
            ?: ALL.first { it.id == SELECTED_PACK_ID }

    /** Whether this phone is on the experimental CPU route (see CpuCaptions). */
    fun cpuRoute(): Boolean = selected().backend == CaptionBackend.CPU

    private fun deviceSoc(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null

    /** The pack the chip table points at for [chip], or null when unsupported. */
    fun forChip(chip: String): NpuModelPack? =
        NpuChips.SUPPORTED.firstOrNull { it.chip.equals(chip, ignoreCase = true) }
            ?.let { ALL.firstOrNull { p -> p.id == it.packId } }

    /** The other pack of the same backend, offered for removal while unselected. */
    fun unselected(selected: NpuModelPack = selected()): NpuModelPack? =
        ALL.firstOrNull { it.id != selected.id && it.backend == selected.backend }

    /** Release files of the sherpa-onnx project; GitHub answers with a redirect to its file host. */
    const val CPU_35_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11.tar.bz2"
    const val EN_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models-qnn-binary-2/" +
            "sherpa-onnx-qnn-SM8750-binary-nemotron-speech-streaming-en-0.6b-1120ms.tar.bz2"
    const val NEMOTRON_35_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models-qnn-binary-3/" +
            "sherpa-onnx-qnn-SM8750-binary-nemotron-3.5-asr-streaming-0.6b-1120ms.tar.bz2"
}
