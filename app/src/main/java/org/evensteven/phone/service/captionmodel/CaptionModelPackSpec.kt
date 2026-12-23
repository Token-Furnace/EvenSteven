package org.evensteven.phone.service.captionmodel

import org.evensteven.phone.service.CaptionModelPack
import org.evensteven.phone.service.moonshine.MoonshineModelManifest
import org.evensteven.phone.service.nemotron.NemotronModelFiles
import org.evensteven.phone.service.nemotron.NemotronModelManifest

/**
 * Everything the one shared downloader/stager/provisioner needs to know
 * about a caption model pack (#834): where its files live under `filesDir`,
 * where they are downloaded from, and their pinned sizes and SHA-256 hashes.
 *
 * Moonshine keeps its historical layout (`models/moonshine/<dir>`) and
 * Nemotron uses `models/<NemotronModelFiles.DIR_NAME>`; both are spelled out
 * here once, as the relative path the provisioner joins to `filesDir`.
 * [MoonshineModelManifest] and [NemotronModelManifest] stay the source of
 * each pack's files, sizes and hashes.
 */
data class CaptionModelPackSpec(
    val pack: CaptionModelPack,
    /** Directory holding the pack's files, relative to `filesDir`. */
    val dirRelativePath: String,
    val baseUrl: String,
    val files: List<String>,
    val sizes: Map<String, Long>,
    val sha256: Map<String, String>,
) {
    init {
        require(pack != CaptionModelPack.NONE) { "NONE has no downloadable files" }
        require(files.toSet() == sizes.keys) { "sizes must cover exactly the pack files" }
        require(files.toSet() == sha256.keys) { "sha256 must cover exactly the pack files" }
    }

    val totalBytes: Long get() = sizes.values.sum()

    /** Whole decimal megabytes, like the existing Moonshine size display. */
    val totalMb: Int get() = (totalBytes / 1_000_000L).toInt()
}

/** The downloadable packs and how to reach the other one from a chosen pack. */
object CaptionModelPacks {

    val MOONSHINE = CaptionModelPackSpec(
        pack = CaptionModelPack.MOONSHINE,
        dirRelativePath = "models/moonshine/${MoonshineModelManifest.MODEL_DIR_NAME}",
        baseUrl = MoonshineModelManifest.BASE_URL,
        files = MoonshineModelManifest.FILES,
        sizes = MoonshineModelManifest.SIZES,
        sha256 = MoonshineModelManifest.SHA256,
    )

    val NEMOTRON = CaptionModelPackSpec(
        pack = CaptionModelPack.NEMOTRON,
        dirRelativePath = "models/${NemotronModelFiles.DIR_NAME}",
        baseUrl = NemotronModelManifest.BASE_URL,
        files = NemotronModelManifest.FILES,
        sizes = NemotronModelManifest.SIZES,
        sha256 = NemotronModelManifest.SHA256,
    )

    /** The spec to download for [pack], or null when there is nothing to download. */
    fun spec(pack: CaptionModelPack): CaptionModelPackSpec? = when (pack) {
        CaptionModelPack.NEMOTRON -> NEMOTRON
        CaptionModelPack.MOONSHINE -> MOONSHINE
        CaptionModelPack.NONE -> null
    }

    /** The pack that becomes unused when [pack] is the chosen one, or null for [CaptionModelPack.NONE]. */
    fun other(pack: CaptionModelPack): CaptionModelPack? = when (pack) {
        CaptionModelPack.NEMOTRON -> CaptionModelPack.MOONSHINE
        CaptionModelPack.MOONSHINE -> CaptionModelPack.NEMOTRON
        CaptionModelPack.NONE -> null
    }
}
