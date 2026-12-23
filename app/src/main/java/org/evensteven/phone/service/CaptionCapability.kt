package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.service.captionmodel.CaptionModelPacks

/**
 * Which one-time caption model pack a phone should download (#834).
 *
 * Fixed interface shared between the capability choice (Task A) and the
 * model download/settings UI (Task B): settings offers only the pack
 * [CaptionCapability.choose] returns, so each user downloads only the model
 * their phone needs.
 */
enum class CaptionModelPack {
    NEMOTRON,
    MOONSHINE,
    NONE,
}

/**
 * Processor path a phone's SoC points at (#834). Only the row matters for
 * [CaptionCapability.choose]: today the NPU and GPU rows are NOT shippable
 * (the Qualcomm NPU licence is unsettled and sherpa-onnx has no Android GPU
 * path), so both rows explicitly fall through to the CPU rule. Keeping them
 * as rows means a future shippable NPU/GPU build changes the row, not the
 * interface.
 */
enum class CaptionComputePath {
    NPU,
    GPU,
    CPU,
}

/**
 * Everything [CaptionCapability.choose] is allowed to decide on (#834).
 *
 * [storedSpeed] and [nemotronTooSlowForOneSide] come from one stored
 * Nemotron speed-check record: `FAST` means both sides together kept up,
 * `SLOW` means only the one-side path is usable, and
 * [nemotronTooSlowForOneSide] means even one side was too slow, which is the
 * only stored result that demotes Nemotron to Moonshine. The device
 * collectors only set the demotion flag when the stored record's key is the
 * Nemotron check's (see [NEMOTRON_SPEED_KEY_PREFIX]).
 */
data class CaptionCapabilityFacts(
    /** Primary device ABI, e.g. `arm64-v8a`. Nemotron needs `arm64-v8a`. */
    val abi: String,
    /** Total device RAM in bytes. */
    val totalRamBytes: Long,
    /** Usable free storage where the model packs live, in bytes. */
    val freeStorageBytes: Long,
    /** SoC description (manufacturer/model/hardware), used for the matrix row. */
    val soc: String = "",
    /** Whether this build bundles the Nemotron engine (`-PnemotronSherpaAar`). */
    val nemotronEngineBundled: Boolean = false,
    /** Whether this build bundles the Moonshine engine (`-PmoonshineEngine`). */
    val moonshineEngineBundled: Boolean = false,
    /** Stored Nemotron speed verdict, or UNKNOWN when none applies to this phone. */
    val storedSpeed: CaptionSpeed = CaptionSpeed.UNKNOWN,
    /** Stored Nemotron verdict: too slow even for one side (fall back to Moonshine). */
    val nemotronTooSlowForOneSide: Boolean = false,
    /** Matrix row for this phone; see [CaptionCapability.computePathForSoc]. */
    val computePath: CaptionComputePath = CaptionComputePath.CPU,
)

/** Cache-key prefix of the Nemotron speed check; the adapter must use it. */
const val NEMOTRON_SPEED_KEY_PREFIX = "nemotron-"

/**
 * Pure choice of the caption model pack for this phone (#834, Task A).
 *
 * Table-driven over [CaptionComputePath] rows. The NPU and GPU rows exist
 * explicitly but are not shippable yet, so they resolve through the CPU row:
 * Nemotron when this build bundles it, the phone is arm64 with enough RAM
 * and free storage, and the stored Nemotron verdict did not prove the phone
 * too slow even for one side; otherwise Moonshine when bundled and it fits;
 * otherwise no downloadable pack.
 */
object CaptionCapability {

    private data class Row(
        val path: CaptionComputePath,
        val resolve: (CaptionCapabilityFacts) -> CaptionModelPack,
    )

    private val ROWS: List<Row> = listOf(
        // NOT shippable now: the Qualcomm NPU licence is unsettled. Falls
        // through to the CPU rule below; do not load a model here.
        Row(CaptionComputePath.NPU) { cpuPack(it) },
        // NOT shippable now: sherpa-onnx has no Android GPU path. Falls
        // through to the CPU rule below; do not load a model here.
        Row(CaptionComputePath.GPU) { cpuPack(it) },
        Row(CaptionComputePath.CPU) { cpuPack(it) },
    )

    fun choose(facts: CaptionCapabilityFacts): CaptionModelPack =
        ROWS.first { it.path == facts.computePath }.resolve(facts)

    /**
     * The hardware-only pack, ignoring the stored speed verdict (#834).
     *
     * The speed check itself depends on this: the check for the hardware
     * pack must keep running even after a demotion, or its stored verdict
     * would be overwritten by the fallback engine's and the choice would
     * flip back and forth between app starts.
     */
    fun hardwarePack(facts: CaptionCapabilityFacts): CaptionModelPack =
        choose(facts.copy(nemotronTooSlowForOneSide = false, storedSpeed = CaptionSpeed.UNKNOWN))

    /**
     * Which downloadable pack's backend a call may run (#834).
     *
     * One call loads at most one downloadable model, so exactly one pack is
     * returned: the [chosen] pack when its model is ready. The one fallback
     * is asymmetric on purpose: a Nemotron-chosen phone whose Nemotron model
     * is missing may run Moonshine when that model is ready (the smaller,
     * always-safe engine), but a Moonshine-chosen phone never falls back to
     * Nemotron — Moonshine was chosen precisely because this phone gated
     * Nemotron out (RAM, storage, ABI or the stored too-slow verdict), and a
     * leftover Nemotron model must not ungate it. When the returned pack's
     * model is missing its backend reports honestly unavailable without
     * loading anything. [CaptionModelPack.NONE] never runs a downloadable model.
     */
    fun downloadableToRun(
        chosen: CaptionModelPack,
        nemotronModelReady: Boolean,
        moonshineModelReady: Boolean,
    ): CaptionModelPack = when (chosen) {
        CaptionModelPack.NONE -> CaptionModelPack.NONE
        CaptionModelPack.NEMOTRON -> when {
            nemotronModelReady -> CaptionModelPack.NEMOTRON
            moonshineModelReady -> CaptionModelPack.MOONSHINE
            else -> CaptionModelPack.NEMOTRON
        }
        CaptionModelPack.MOONSHINE -> CaptionModelPack.MOONSHINE
    }

    private fun cpuPack(facts: CaptionCapabilityFacts): CaptionModelPack = when {
        nemotronEligible(facts) -> CaptionModelPack.NEMOTRON
        moonshineEligible(facts) -> CaptionModelPack.MOONSHINE
        else -> CaptionModelPack.NONE
    }

    private fun nemotronEligible(facts: CaptionCapabilityFacts): Boolean =
        facts.nemotronEngineBundled &&
            // The pinned sherpa-onnx build and the int8 encoder are arm64 only.
            facts.abi.trim() == ARM64_ABI &&
            facts.totalRamBytes >= MIN_NEMOTRON_RAM_BYTES &&
            facts.freeStorageBytes >= requiredBytes(CaptionModelPacks.NEMOTRON.totalBytes) &&
            // A stored SLOW is only the one-side path; this flag is the
            // stored proof that even one side was too slow.
            !facts.nemotronTooSlowForOneSide

    private fun moonshineEligible(facts: CaptionCapabilityFacts): Boolean =
        facts.moonshineEngineBundled &&
            facts.freeStorageBytes >= requiredBytes(CaptionModelPacks.MOONSHINE.totalBytes)

    /** Pack bytes plus the downloader's own free-space margin. */
    private fun requiredBytes(packBytes: Long): Long = packBytes + DOWNLOAD_SPACE_MARGIN_BYTES

    /**
     * Matrix row for a SoC description (#834): a known NPU-bearing SoC takes
     * the NPU row, a known GPU-only description the GPU row, anything else
     * the CPU row. Today both accelerator rows fall through to CPU, so a
     * miss here cannot change the chosen pack; it only keeps the row honest
     * when an accelerator path becomes shippable.
     */
    fun computePathForSoc(soc: String): CaptionComputePath {
        val name = soc.lowercase()
        return when {
            NPU_SOC_MARKERS.any(name::contains) -> CaptionComputePath.NPU
            GPU_SOC_MARKERS.any(name::contains) -> CaptionComputePath.GPU
            else -> CaptionComputePath.CPU
        }
    }

    const val ARM64_ABI = "arm64-v8a"

    /**
     * Smallest total RAM for the Nemotron pack (#834).
     *
     * The int8 encoder alone is 658 MB on disk (the English pack measured
     * 860 MB of app memory on a Galaxy S25; the 3.5 pack is unmeasured
     * on a phone and differs only in its decoder/joiner, +12 MB). That figure is the
     * resident model plus sherpa-onnx/ONNX workspace, before the telephony
     * stack, Android, and any second stream transient during load. On a
     * 4 GB phone the model would take over a fifth of all RAM before the OS
     * gets any, which puts the dialer itself at the mercy of the low-memory
     * killer mid-call. At 6 GiB the measured footprint is under a sixth of
     * RAM and the call keeps headroom; below it, Moonshine is the pack.
     */
    val MIN_NEMOTRON_RAM_BYTES: Long = 6L * 1024 * 1024 * 1024

    /** Mirrors `CaptionModelDownloader`'s free-space margin (50 MiB). */
    val DOWNLOAD_SPACE_MARGIN_BYTES: Long = 50L * 1024 * 1024

    private val NPU_SOC_MARKERS = listOf(
        "snapdragon", "hexagon", "qcom", "qualcomm", "kirin", "tensor",
        "dimensity", "apu", "exynos",
    )

    private val GPU_SOC_MARKERS = listOf(
        "adreno", "mali", "immortalis", "xclipse", "powervr",
    )
}
