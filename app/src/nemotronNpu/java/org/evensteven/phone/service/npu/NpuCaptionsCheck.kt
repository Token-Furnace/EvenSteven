package org.evensteven.phone.service.npu

/**
 * The support questions for live NPU captions (#834), split in two:
 *
 *  - [hardwareResult] is the phone question behind
 *    `LiveCaptionsSupport.supported()` in the main process: arm64, the
 *    chip has a compiled model in [NpuChipModels.TABLE] (only SM8750
 *    now; `Build.SOC_MODEL` only selects the row, it is not proof by
 *    itself), and the `:npu` process loads the driver (the binder
 *    hardware probe in [DeviceNpuCaptionsCheck]). The MODEL FILES are
 *    deliberately not part of it: a supported phone without the model
 *    shows the normal captions switch and offers the download.
 *  - [result] is the engine question: [hardwareResult]'s gates plus
 *    the compiled model files for that row present at their pinned
 *    sizes ([NpuModelFiles]). Captions in a call without the model
 *    are unavailable; the call itself is untouched.
 *
 * The expensive `:npu` probe verdict is remembered per
 * `Build.FINGERPRINT` + versionCode ([NpuSupportCache]); a crash of the
 * `:npu` process while probing is [Reason.DRIVER_UNAVAILABLE], cached like
 * any other verdict, never a crash of this (main) process. Both
 * questions share that cache: a hardware verdict is never polluted by
 * missing model files, because the file gate is checked before probing
 * in [result] and not at all in [hardwareResult].
 *
 * Either may block for up to one probe budget on an uncached verdict:
 * call them off the main thread and never on an audio thread.
 */
interface NpuCaptionsCheck {

    sealed interface Result {
        data object Supported : Result

        data class Unsupported(val reason: Reason) : Result
    }

    /** Category-only reasons; [token] is the only form ever logged. */
    enum class Reason(val token: String) {
        NOT_ARM64("not_arm64"),
        NO_COMPILED_MODEL_FOR_CHIP("no_compiled_model_for_chip"),
        MODEL_FILES_MISSING("model_files_missing"),
        DRIVER_UNAVAILABLE("driver_unavailable"),
        BACKEND_OPEN_FAILED("backend_open_failed"),
        PROBE_TIMEOUT("probe_timeout"),
    }

    /** Engine-ready: hardware plus the model's pinned files on disk. */
    fun result(): Result

    /** Hardware only: arm64, chip in the table, driver probe passed. */
    fun hardwareResult(): Result = result()
}

/**
 * Remembered probe verdicts, keyed by fingerprint + versionCode (see
 * [DeviceNpuCaptionsCheck.cacheKey]). Only the expensive `:npu` probe
 * verdict is cached; the cheap arm64 / chip-table / model-file gates are
 * re-derived on every call, so pushing model files onto a phone takes
 * effect without an app or OS update while a crashed probe is not retried.
 */
interface NpuSupportCache {
    fun get(key: String): NpuCaptionsCheck.Result?
    fun put(key: String, result: NpuCaptionsCheck.Result)
}

/** In-memory cache (JVM tests, and a process lifetime default). */
class MemoryNpuSupportCache : NpuSupportCache {
    private val values = HashMap<String, NpuCaptionsCheck.Result>()

    @Synchronized
    override fun get(key: String): NpuCaptionsCheck.Result? = values[key]

    @Synchronized
    override fun put(key: String, result: NpuCaptionsCheck.Result) {
        values[key] = result
    }
}
