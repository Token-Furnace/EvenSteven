package org.evensteven.phone.service.npu

import org.evensteven.phone.service.npucaption.NpuChips
import org.evensteven.phone.service.npucaption.NpuModelPacks

/**
 * Chips that have a compiled model for the NPU captions service (#834).
 *
 * Derived from the pack table (part C): a chip row from [NpuChips], the
 * pack it points at from [NpuModelPacks], and that pack's directory and
 * pinned file sizes. There is no second size/dir table here, so the
 * selected pack is the one constant that swaps the engine's model.
 * `Build.SOC_MODEL` selects a row here; it is not proof by itself -
 * hardware support additionally requires the `:npu` process to load
 * the driver (see [DeviceNpuCaptionsCheck.hardwareResult]), and the
 * engine additionally requires that row's files at their pinned sizes.
 * Only SM8750 has a compiled model today.
 */
object NpuChipModels {

    data class CompiledModel(
        val socModel: String,
        val dirName: String,
        val modelFiles: List<NpuModelFiles.ModelFile>,
    )

    val TABLE: List<CompiledModel> = NpuChips.SUPPORTED.mapNotNull { chip ->
        val pack = NpuModelPacks.ALL.firstOrNull { it.id == chip.packId } ?: return@mapNotNull null
        CompiledModel(
            socModel = chip.chip,
            dirName = pack.dirName,
            modelFiles = pack.files.map { NpuModelFiles.ModelFile(it.name, it.bytes) },
        )
    }

    /** The row of the CPU route (#834): any chip the gate lets through, see CpuCaptions. */
    val CPU = NpuModelPacks.CPU_35.let { pack ->
        CompiledModel(
            socModel = pack.chip,
            dirName = pack.dirName,
            modelFiles = pack.files.map { NpuModelFiles.ModelFile(it.name, it.bytes) },
        )
    }

    fun forSocModel(socModel: String?): CompiledModel? {
        val chip = socModel?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return TABLE.firstOrNull { it.socModel.equals(chip, ignoreCase = true) }
    }
}
