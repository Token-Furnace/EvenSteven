package org.evensteven.phone.service.nemotron

/**
 * The pinned Nemotron 3.5 ASR Streaming 0.6B (1120 ms, int8) model set (#834).
 *
 * [NemotronModelFiles] is the single source of the directory and file names
 * (and of each file's size and SHA-256); this manifest only adds the one
 * download [BASE_URL] and shapes those values like
 * `MoonshineModelManifest`, so both packs go through the same downloader
 * (`CaptionModelDownloader`), stager and provisioner.
 *
 * The files are never in the APK or the repository. They are downloaded once,
 * on the user's request, from [BASE_URL], which serves exactly the bytes
 * pinned in [SHA256]; every file is hash-checked before it gets its real
 * name. Calls never use the network for captions.
 *
 * Source: the sherpa-onnx project's own published int8 conversion of
 * NVIDIA's `nvidia/nemotron-3.5-asr-streaming-0.6b` (the conversion's
 * README links that upstream repository), pinned by repository commit in
 * [BASE_URL]. We do not host or re-convert the weights.
 *
 * Licence: OpenMDW License Agreement 1.1 (the licence named on NVIDIA's
 * upstream model card; no indemnity clause, outputs unrestricted, and
 * redistribution must retain a copy of the agreement plus copyright/origin
 * notices). The full text ships in the app under `assets/licenses/`, the
 * [NOTICE] attribution is shown in the download consent dialog before any
 * byte is fetched, and the same notice ships as `nemotron-NOTICE.txt`.
 * This replaces the English-only pack, which was under NVIDIA's Open
 * Model License with an indemnity clause.
 */
object NemotronModelManifest {

    /** The one download base URL; it serves exactly the bytes pinned in [SHA256]. */
    const val BASE_URL =
        "https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11/resolve/cba1c96ca5ef0e8393b50584ae153a79145dc492"

    /** Origin attribution retained with the model, per OpenMDW-1.1. */
    const val NOTICE =
        "Nemotron 3.5 ASR Streaming 0.6B by NVIDIA Corporation, licensed under the OpenMDW License Agreement 1.1"

    /** Exact file sizes, for progress, free-space and truncation checks. */
    val SIZES: Map<String, Long> = NemotronModelFiles.FILES.associate { it.name to it.bytes }

    val FILES: List<String> = NemotronModelFiles.FILES.map { it.name }

    val SHA256: Map<String, String> = NemotronModelFiles.FILES.associate { it.name to it.sha256 }
}
