package org.evensteven.phone.service.npucaption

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

    /** The selected pack: one constant. */
    fun selected(): NpuModelPack = ALL.first { it.id == SELECTED_PACK_ID }

    /** The pack the chip table points at for [chip], or null when unsupported. */
    fun forChip(chip: String): NpuModelPack? =
        NpuChips.SUPPORTED.firstOrNull { it.chip.equals(chip, ignoreCase = true) }
            ?.let { ALL.firstOrNull { p -> p.id == it.packId } }

    /** The Parakeet 110M CTC int8 model for the phone's own processor (#1471).
     * Not in the chip table, not selectable for live captions, not in the
     * captions settings - voicemail transcription only. CC-BY-4.0, attribution
     * in licenses/parakeet-NOTICE.txt. */
    val PARAKEET_CPU = NpuModelPack(
        id = "parakeet-cpu",
        displayName = "Parakeet 110M",
        chip = "",
        url = PARAKEET_ARCHIVE_URL,
        archiveBytes = 104337827,
        archiveSha256 = "17f945007b52ccd8b7200ffc7c5652e9e8e961dfdf479cefcabd06cf5703630b",
        files = listOf(
            NpuModelFile("model.int8.onnx", 131652171, "9177a9146cf32ee0cc8152276ef95116f312018d316be37ccf57f7efea81fc1a"),
            NpuModelFile("tokens.txt", 9953, "450e56bd2f036fe5b6aa821865838cc5aa9d8b0106134ce9a9ba0664abe6cd10"),
        ),
        storedBytes = 131652171 + 9953,
        dirName = "parakeet-tdt-ctc-110m-en-36000-int8",
        language = "en",
        licence = ModelLicence(
            id = "CC-BY-4.0",
            version = "4.0",
            // Owner adds the original legal text; point at the notice (no invented licence text).
            assetPath = "licenses/parakeet-NOTICE.txt",
            noticeAsset = "licenses/parakeet-NOTICE.txt",
            needsAcceptance = false,
        ),
    )

    /** Caption packs only (selectable for live captions). */
    val CAPTION_PACKS = listOf(NEMOTRON_35, EN_06B)

    val ALL = listOf(NEMOTRON_35, EN_06B, PARAKEET_CPU)

    /** The other caption pack of the chip, offered for removal while unselected. Never the CPU pack. */
    fun unselected(): NpuModelPack? = CAPTION_PACKS.firstOrNull { it.id != SELECTED_PACK_ID }

    /** The pack for voicemail-on-CPU transcription, or null when it is not on the table. */
    fun parakeetCpu(): NpuModelPack? = ALL.firstOrNull { it.id == "parakeet-cpu" }

    /** Release files of the sherpa-onnx project; GitHub answers with a redirect to its file host. */
    const val EN_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models-qnn-binary-2/" +
            "sherpa-onnx-qnn-SM8750-binary-nemotron-speech-streaming-en-0.6b-1120ms.tar.bz2"
    const val NEMOTRON_35_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models-qnn-binary-3/" +
            "sherpa-onnx-qnn-SM8750-binary-nemotron-3.5-asr-streaming-0.6b-1120ms.tar.bz2"
    const val PARAKEET_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8.tar.bz2"
}
