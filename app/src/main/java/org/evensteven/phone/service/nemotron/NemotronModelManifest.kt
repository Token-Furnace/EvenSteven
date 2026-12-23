package org.evensteven.phone.service.nemotron

/**
 * The pinned Nemotron Speech Streaming EN 0.6B int8 model set (#834).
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
 * Licence: NVIDIA Open Model License (commercial use allowed). Distribution
 * needs a copy of that agreement and the [NOTICE] text in a Notice file with
 * the model; both ship in the app under `assets/licenses/`, and [NOTICE] is
 * shown next to the download button in settings.
 */
object NemotronModelManifest {

    /** The one download base URL; it serves exactly the bytes pinned in [SHA256]. */
    const val BASE_URL =
        "https://huggingface.co/csukuangfj/sherpa-onnx-nemotron-speech-streaming-en-0.6b-int8-2026-01-14/resolve/f13b0c6a48186fdd9fdd8d203b9527b0b709b09f"

    /** The attribution line the NVIDIA Open Model License requires in a Notice file. */
    const val NOTICE = "Licensed by NVIDIA Corporation under the NVIDIA Open Model License"

    /** Exact file sizes, for progress, free-space and truncation checks. */
    val SIZES: Map<String, Long> = NemotronModelFiles.FILES.associate { it.name to it.bytes }

    val FILES: List<String> = NemotronModelFiles.FILES.map { it.name }

    val SHA256: Map<String, String> = NemotronModelFiles.FILES.associate { it.name to it.sha256 }
}
