package org.evensteven.phone.service.npu

import java.io.File
import org.evensteven.phone.service.npucaption.NpuModelPack
import org.evensteven.phone.service.npucaption.NpuModelPacks

/**
 * The model files of the lab NPU service (#834). They are never in the APK
 * or the repository: the downloader (or `adb`/`run-as` on test phones)
 * puts them into filesDir/models/<the selected pack's directory>.
 *
 * One source of truth: names, pinned sizes and the directory all come
 * from [NpuModelPacks.selected] (part C), never from a second table
 * here - swapping the selected pack swaps what this service loads.
 * The pinned sizes refuse an interrupted copy instead of crashing the
 * native loader.
 */
class NpuModelFiles(private val filesDir: File) {
    val pack: NpuModelPack = NpuModelPacks.selected()
    val dir: File = File(filesDir, "models/${pack.dirName}")

    fun path(name: String): String = File(dir, name).absolutePath

    fun present(): Boolean = presentFor(pack.dirName, FILES)

    /** Pinned-size presence for one [NpuChipModels] row (its own directory and file set). */
    fun presentFor(dirName: String, expected: List<ModelFile>): Boolean {
        val modelDir = File(filesDir, "models/$dirName")
        return expected.all { File(modelDir, it.name).length() == it.bytes }
    }

    data class ModelFile(val name: String, val bytes: Long)

    companion object {
        val DIR_NAME: String = NpuModelPacks.selected().dirName
        const val ENCODER_BIN = "encoder.bin"
        const val DECODER_BIN = "decoder.bin"
        const val JOINER_BIN = "joiner.bin"
        const val TOKENS = "tokens.txt"

        val FILES: List<ModelFile> = NpuModelPacks.selected().files.map { packFile ->
            ModelFile(packFile.name, packFile.bytes)
        }
    }
}
