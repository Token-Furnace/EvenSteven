package org.evensteven.phone.service.nemotron

import java.io.File

/**
 * The model files of the Nemotron engine (#834) and the single source of
 * their directory and file names, sizes and SHA-256 values:
 * [NemotronModelManifest] derives its pinned sets from [FILES], and the
 * shared downloader (`CaptionModelDownloader`) verifies every downloaded
 * file against them. Lab builds may also hand-copy the files into the app's
 * private files folder with `adb`; the sizes then catch an interrupted copy,
 * which would crash the native loader. They are never in the APK or the
 * repository.
 *
 * The pinned set is Nemotron 3.5 ASR Streaming 0.6B at the 1120 ms chunk
 * size, int8 sherpa-onnx package (the same step length the English pack
 * used). Sizes/hashes are the files at the pinned commit in
 * [NemotronModelManifest.BASE_URL]; `tokens.txt` was hashed locally from
 * that exact download, the ONNX hashes are its LFS oids.
 */
class NemotronModelFiles(filesDir: File) {
    val dir: File = File(filesDir, "models/$DIR_NAME")

    fun path(name: String): String = File(dir, name).absolutePath

    fun present(): Boolean = FILES.all { File(dir, it.name).length() == it.bytes }

    data class ModelFile(val name: String, val bytes: Long, val sha256: String)

    companion object {
        const val DIR_NAME = "nemotron-3-5-asr-streaming-0.6b-1120ms-int8"
        const val ENCODER = "encoder.int8.onnx"
        const val DECODER = "decoder.int8.onnx"
        const val JOINER = "joiner.int8.onnx"
        const val TOKENS = "tokens.txt"

        val FILES = listOf(
            ModelFile(ENCODER, 657_601_521L, "2fff2166acaa535bd969fb223c1f0783d71029f143cb298bc54c2afe85abf772"),
            ModelFile(DECODER, 14_978_075L, "19f9c98fc6d0a2c33a65a43b36fdb2e914c26c0aa9764be3aebc502a1e982fb0"),
            ModelFile(JOINER, 9_504_438L, "4101c7c679a0bc30483794b27a059e34e79232aa2068d78d51231a22c8b0d7ce"),
            ModelFile(TOKENS, 131_440L, "729cc103155bafa785f9cd45746cd41cabe97eab7182fc04d594129587958f8a"),
        )
    }
}
