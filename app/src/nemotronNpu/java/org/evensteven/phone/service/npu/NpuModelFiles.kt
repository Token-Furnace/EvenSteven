package org.evensteven.phone.service.npu

import java.io.File

/**
 * The model files of the lab NPU service (#834). They are never in the APK
 * or the repository: `adb`/`run-as` puts them into
 * filesDir/models/nemotron-npu-1120 of this app (debug builds). All four
 * sizes are pinned from the bench copy, so an interrupted copy is refused
 * instead of crashing the native loader; the tokens file is the same
 * export EvenSteven pins for its CPU model.
 */
class NpuModelFiles(filesDir: File) {
    val dir: File = File(filesDir, "models/$DIR_NAME")

    fun path(name: String): String = File(dir, name).absolutePath

    fun present(): Boolean = FILES.all { File(dir, it.name).length() == it.bytes }

    data class ModelFile(val name: String, val bytes: Long)

    companion object {
        const val DIR_NAME = "nemotron-npu-1120"
        const val ENCODER_BIN = "encoder.bin"
        const val DECODER_BIN = "decoder.bin"
        const val JOINER_BIN = "joiner.bin"
        const val TOKENS = "tokens.txt"

        val FILES = listOf(
            ModelFile(ENCODER_BIN, 607_068_160L),
            ModelFile(DECODER_BIN, 14_540_800L),
            ModelFile(JOINER_BIN, 1_826_816L),
            ModelFile(TOKENS, 8_952L),
        )
    }
}
