package org.evensteven.phone.service.npu

import java.io.File
import org.evensteven.phone.service.npucaption.NpuModelDownloader
import org.evensteven.phone.service.npucaption.NpuModelPack
import org.evensteven.phone.service.npucaption.NpuModelPacks

/**
 * The model files of the NPU captions service (#834). They are never in the APK
 * or the repository: the downloader (or `adb`/`run-as` on test phones)
 * puts them into filesDir/models/<the selected pack's directory>.
 *
 * One source of truth: names, pinned sizes and the directory all come
 * from [NpuModelPacks.selected] (part C), never from a second table
 * here - swapping the selected pack swaps what this service loads.
 * The pinned sizes and the downloader's `.staged` marker refuse an
 * unfinished copy instead of crashing the native loader. Files copied by hand
 * need the marker too: the pack id as its whole text, without a line break.
 */
class NpuModelFiles(private val filesDir: File) {
    val pack: NpuModelPack = NpuModelPacks.selected()
    val dir: File = File(filesDir, "models/${pack.dirName}")

    fun path(name: String): String = File(dir, name).absolutePath

    /** The pack's file for one part of the model: "encoder", "decoder", "joiner" or "tokens". */
    fun part(prefix: String): String = path(pack.files.first { it.name.startsWith(prefix) }.name)

    fun present(): Boolean = presentFor(pack.dirName, FILES)

    /** The one rule for "the model is complete" for a [NpuChipModels] row, in both processes. */
    fun presentFor(dirName: String, expected: List<ModelFile>): Boolean {
        val modelDir = File(filesDir, "models/$dirName")
        val rowPack = NpuModelPacks.ALL.firstOrNull { it.dirName == dirName } ?: return false
        return NpuModelDownloader.staged(modelDir, rowPack) &&
            expected.all { File(modelDir, it.name).length() == it.bytes }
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
