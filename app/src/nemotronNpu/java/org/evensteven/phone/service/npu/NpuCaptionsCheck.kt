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
 * `:npu` process while probing is [Reason.DRIVER_UNAVAILABLE], never a
 * crash of this (main) process. A pass is remembered at once. A failure is
 * remembered only when it happens again after a later app start: Android may
 * have ended the `:npu` process for memory, on a phone that can do it. The
 * two questions have separate memories, so a model that does not open never
 * makes the phone count as unsupported.
 *
 * Either may block for up to one probe budget on an uncached verdict:
 * call them off the main thread and never on an audio thread.
 */
interface NpuCaptionsCheck {

    sealed interface Result {
        data object Supported : Result

        /** [confirmed] is false after the first failed probe: that may have been bad luck. */
        data class Unsupported(val reason: Reason, val confirmed: Boolean = true) : Result
    }

    /** Category-only reasons; [token] is the only form ever logged. */
    enum class Reason(val token: String) {
        NOT_ARM64("not_arm64"),
        NO_COMPILED_MODEL_FOR_CHIP("no_compiled_model_for_chip"),
        MODEL_FILES_MISSING("model_files_missing"),
        DRIVER_UNAVAILABLE("driver_unavailable"),
        BACKEND_OPEN_FAILED("backend_open_failed"),
        PROBE_TIMEOUT("probe_timeout"),

        /** CPU route: the self-test could not keep up with two people speaking. */
        TOO_SLOW("too_slow"),

        /** CPU route: no passed self-test yet, so no captions in a call yet. */
        NOT_TESTED("not_tested"),
    }

    /** Engine-ready: hardware plus the model's pinned files on disk. */
    fun result(): Result

    /** Hardware only: arm64, chip in the table, driver probe passed. */
    fun hardwareResult(): Result = result()
}

/**
 * Remembered probe verdicts, keyed by fingerprint + versionCode, and for
 * questions about a model also by that model and its test (see
 * [DeviceNpuCaptionsCheck.cacheKey]). Only the expensive `:npu` probe
 * verdict is cached; the cheap arm64 / chip-table / model-file gates are
 * re-derived on every call, so pushing model files onto a phone takes
 * effect without an app or OS update while a probe that failed after two app
 * starts is not retried.
 */
interface NpuSupportCache {
    fun get(key: String): NpuCaptionsCheck.Result?
    fun put(key: String, result: NpuCaptionsCheck.Result)

    /** The app start that saw the first failed probe for [key], or null. */
    fun firstFailure(key: String): String?
    fun putFirstFailure(key: String, appStart: String)

    /** The last measured speed for [key] (#1543), whatever the verdict was. */
    fun speed(key: String): SpeedRecord?
    fun putSpeed(key: String, record: SpeedRecord)
}

/**
 * One result of the CPU speed test. [load] is processing time per time of
 * speech with two people speaking, [limit] what was allowed then.
 */
data class SpeedRecord(val load: Double, val limit: Double, val measuredAtMs: Long) {
    fun encode(): String = "$load;$limit;$measuredAtMs"

    companion object {
        fun decode(raw: String?): SpeedRecord? {
            val part = raw?.split(';')?.takeIf { it.size == 3 } ?: return null
            return SpeedRecord(
                part[0].toDoubleOrNull() ?: return null,
                part[1].toDoubleOrNull() ?: return null,
                part[2].toLongOrNull() ?: return null,
            )
        }
    }
}

/** In-memory cache (JVM tests, and a process lifetime default). */
class MemoryNpuSupportCache : NpuSupportCache {
    private val values = HashMap<String, NpuCaptionsCheck.Result>()
    private val failures = HashMap<String, String>()
    private val speeds = HashMap<String, SpeedRecord>()

    @Synchronized
    override fun get(key: String): NpuCaptionsCheck.Result? = values[key]

    @Synchronized
    override fun put(key: String, result: NpuCaptionsCheck.Result) {
        values[key] = result
        failures.remove(key)
    }

    @Synchronized
    override fun firstFailure(key: String): String? = failures[key]

    @Synchronized
    override fun putFirstFailure(key: String, appStart: String) {
        failures[key] = appStart
    }

    @Synchronized
    override fun speed(key: String): SpeedRecord? = speeds[key]

    @Synchronized
    override fun putSpeed(key: String, record: SpeedRecord) {
        speeds[key] = record
    }
}
