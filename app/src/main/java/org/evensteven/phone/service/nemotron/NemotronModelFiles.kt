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
 */
class NemotronModelFiles(filesDir: File) {
    val dir: File = File(filesDir, "models/$DIR_NAME")

    fun path(name: String): String = File(dir, name).absolutePath

    fun present(): Boolean = FILES.all { File(dir, it.name).length() == it.bytes }

    data class ModelFile(val name: String, val bytes: Long, val sha256: String)

    companion object {
        const val DIR_NAME = "nemotron-streaming-en-0.6b-int8"
        const val ENCODER = "encoder.int8.onnx"
        const val DECODER = "decoder.int8.onnx"
        const val JOINER = "joiner.int8.onnx"
        const val TOKENS = "tokens.txt"

        val FILES = listOf(
            ModelFile(ENCODER, 652_916_830L, "2f6ae81fe4ccd69ef04cdf048ecd49628e2d3148a6195e152a91b4d2497952dc"),
            ModelFile(DECODER, 7_257_753L, "1fb1795cb46e7d0e99b2e096eae83f7e324294e895975a1a894b0384cbbe37f6"),
            ModelFile(JOINER, 1_735_862L, "a3f41dccc0f67f37e4210051d1c39a29d473c841cfc32fe574135bac890db91d"),
            ModelFile(TOKENS, 8_952L, "dc0b4584ab2e4ddbf888425c076c61b736e7356a015250db7d307e6f1a8188ff"),
        )
    }
}
