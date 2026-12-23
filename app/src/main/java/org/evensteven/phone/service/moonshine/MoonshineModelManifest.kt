package org.evensteven.phone.service.moonshine

/**
 * The pinned Moonshine Medium Streaming English model set (#834, DESIGN-B 1/3).
 *
 * The 8 files are one complete streaming set with their canonical names; the
 * loader expects them flat in one directory (`loadFromFiles(dir, arch = 5)`).
 * [SHA256] is the model identity: it was read from the SDK extras
 * `SHA256SUMS` and re-checked with `sha256sum` on an EvenSteven builder.
 * Model and code are MIT (Moonshine).
 *
 * The files are bundled as APK assets (lab builds, `-PmoonshineModelsDir`) or
 * downloaded once on the user's request ([MoonshineModelProvisioner]) from the
 * publisher's dated, unchanging directory [BASE_URL]. Calls never use the
 * network for captions, and the library's own AssetDownloader is never used.
 */
object MoonshineModelManifest {

    const val ARCH_MEDIUM_STREAMING = 5

    /** Directory name under filesDir/models/moonshine. */
    const val MODEL_DIR_NAME = "medium-streaming-en"

    /** The publisher's dated directory; it serves exactly the bytes pinned in [SHA256]. */
    const val BASE_URL =
        "https://download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02"

    /** Changes with the model: results measured with another one are not valid. */
    val MODEL_VERSION: String get() = MODEL_DIR_NAME + "/" + BASE_URL.substringAfterLast('/')

    /** Exact file sizes, for progress, free-space and truncation checks. */
    val SIZES: Map<String, Long> = mapOf(
        "adapter.ort" to 3_651_256L,
        "cross_kv.ort" to 11_643_720L,
        "decoder_kv.ort" to 147_137_432L,
        "encoder.ort" to 94_705_336L,
        "frontend.model.ort" to 28_768L,
        "frontend.weights.ort" to 11_889_512L,
        "streaming_config.json" to 513L,
        "tokenizer.bin" to 249_974L,
    )

    val FILES: List<String> = listOf(
        "adapter.ort",
        "cross_kv.ort",
        "decoder_kv.ort",
        "encoder.ort",
        "frontend.model.ort",
        "frontend.weights.ort",
        "streaming_config.json",
        "tokenizer.bin",
    )

    val SHA256: Map<String, String> = mapOf(
        "adapter.ort" to "cbc25da09b781d3c7e4519fe7e7869d47caa6659e73b7d6f3dcc00613a5947af",
        "cross_kv.ort" to "5a93856515ee2ba577ab968f1238a55b84e6d4cc55b005f7d82d618d7b2db0fc",
        "decoder_kv.ort" to "83916c35fe11999ab1034cbc840602268b4f054282d4d7e0376ff2e55dcd4810",
        "encoder.ort" to "29ceb7c83876b44a2c47200f5f864c602e4a91d80fd8a09b17246b5b64f2341d",
        "frontend.model.ort" to "70d3b8de94e3b8e3b81b0fbb019e32a67d3eb40a174292e0db2e3536bdd833ba",
        "frontend.weights.ort" to "627934b415c8db6f275a14e59ff419436b27279e00bbc8ea30a274973dfc6dec",
        "streaming_config.json" to "28e83b7a28e91472692a035e0dae3116422ae43aeb2bef5ed822c44ce89b88af",
        "tokenizer.bin" to "6884b35fd6377d4c4d32336a0bc152f36b64d1e45b6503683cdc238250a8472d",
    )
}
