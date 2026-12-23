package org.evensteven.phone.data

import org.evensteven.phone.model.CaptionsEngine

/**
 * Honest availability of the captions ASR engines (#834, DESIGN-C 4.2).
 *
 * Pure and Android-free so it stays testable on the JVM: [verdict] answers
 * "can this build actually run engine X?" and [resolveAuto] applies the AUTO
 * order. AUTO never selects an engine whose verdict is not [Available]: a
 * bundled engine whose runtime status is unknown, downloadable, downloading or
 * unavailable is skipped - the S20 defect was AUTO binding ML Kit Advanced on a
 * device without AICore and never falling back.
 *
 * [CaptionsEngineFacts] carries both build facts (which engines this APK
 * bundles) and device facts (ML Kit `checkStatus` per mode, Moonshine model
 * files actually present). Callers that only know build flags use the legacy
 * overloads, which treat a bundled ML Kit as [CaptionsEngineStatus.AVAILABLE]
 * (the pre-#834 behaviour for the settings UI); the call path passes real
 * device facts.
 */
sealed interface CaptionsEngineVerdict {
    data object Available : CaptionsEngineVerdict
    data class Unavailable(val reason: String) : CaptionsEngineVerdict

    /**
     * The engine exists in this build but needs a one-time on-device model
     * download (ML Kit). Provisioning is offered in settings only, never
     * mid-call; the download itself belongs to the engine backend.
     */
    data object NeedsProvisioning : CaptionsEngineVerdict
}

/** Runtime ML Kit / Moonshine status as the device reports it (never a build-flag guess). */
enum class CaptionsEngineStatus {
    AVAILABLE,
    DOWNLOADABLE,
    DOWNLOADING,
    UNAVAILABLE,
    UNKNOWN,
    ;

    companion object {
        /** Maps a `checkStatus`-style value; anything not listed is [UNKNOWN]. */
        fun fromCheckStatus(value: Int): CaptionsEngineStatus = when (value) {
            0 -> UNAVAILABLE
            1 -> DOWNLOADABLE
            2 -> DOWNLOADING
            3 -> AVAILABLE
            else -> UNKNOWN
        }
    }
}

/**
 * Everything [CaptionsEngineAvailability] is allowed to decide on.
 *
 * Build facts: [engineFree], [mlkitBundled] (`-PmlkitEngine`), [moonshineBundled]
 * (`-PmoonshineEngine`). Device facts: [moonshineModelPresent] (APK assets or a
 * verified staged copy), [mlkitAdvancedStatus] / [mlkitBasicStatus] (ML Kit
 * `checkStatus` per mode). Defaults are the honest pessimistic values: nothing
 * bundled, nothing probed.
 */
data class CaptionsEngineFacts(
    val engineFree: Boolean = false,
    val mlkitBundled: Boolean = false,
    val moonshineBundled: Boolean = false,
    val moonshineModelPresent: Boolean = false,
    val mlkitAdvancedStatus: CaptionsEngineStatus = CaptionsEngineStatus.UNKNOWN,
    val mlkitBasicStatus: CaptionsEngineStatus = CaptionsEngineStatus.UNKNOWN,
)

object CaptionsEngineAvailability {

    /**
     * Availability of [engine] given [facts]. Manual verdicts stay honest: an
     * engine that cannot run reports unavailable with a reason; nothing is
     * silently substituted inside this function.
     */
    fun verdict(engine: CaptionsEngine, facts: CaptionsEngineFacts): CaptionsEngineVerdict =
        when (engine) {
            CaptionsEngine.AUTO -> CaptionsEngineVerdict.Available
            CaptionsEngine.MLKIT_BASIC ->
                mlKitVerdict(facts, facts.mlkitBasicStatus)
            CaptionsEngine.MLKIT_ADVANCED ->
                mlKitVerdict(facts, facts.mlkitAdvancedStatus)
            CaptionsEngine.MOONSHINE -> when {
                !facts.moonshineBundled ->
                    CaptionsEngineVerdict.Unavailable("engine not bundled in this build")
                !facts.moonshineModelPresent ->
                    CaptionsEngineVerdict.Unavailable("model files not bundled or provisioned")
                else -> CaptionsEngineVerdict.Available
            }
        }

    private fun mlKitVerdict(
        facts: CaptionsEngineFacts,
        status: CaptionsEngineStatus,
    ): CaptionsEngineVerdict = when {
        facts.engineFree -> CaptionsEngineVerdict.Unavailable("not available in this build")
        !facts.mlkitBundled -> CaptionsEngineVerdict.Unavailable("engine not bundled in this build")
        else -> when (status) {
            CaptionsEngineStatus.AVAILABLE -> CaptionsEngineVerdict.Available
            CaptionsEngineStatus.DOWNLOADABLE -> CaptionsEngineVerdict.NeedsProvisioning
            CaptionsEngineStatus.DOWNLOADING ->
                CaptionsEngineVerdict.Unavailable("model download in progress")
            CaptionsEngineStatus.UNAVAILABLE ->
                CaptionsEngineVerdict.Unavailable(
                    "Speech Services by Google / AICore missing or device unsupported"
                )
            CaptionsEngineStatus.UNKNOWN -> CaptionsEngineVerdict.Unavailable("availability unknown")
        }
    }

    /**
     * AUTO resolution: MLKIT_ADVANCED, then MLKIT_BASIC, then MOONSHINE, and
     * [CaptionsEngine.AUTO] itself when none is available (the caller shows the
     * unavailable state and logs `captions unavailable engine=...`). Only an
     * [CaptionsEngineVerdict.Available] engine is ever returned - never
     * [CaptionsEngineVerdict.NeedsProvisioning].
     */
    fun resolveAuto(facts: CaptionsEngineFacts): CaptionsEngine {
        for (engine in AUTO_ORDER) {
            if (verdict(engine, facts) is CaptionsEngineVerdict.Available) return engine
        }
        return CaptionsEngine.AUTO
    }

    private val AUTO_ORDER: List<CaptionsEngine> = listOf(
        CaptionsEngine.MLKIT_ADVANCED,
        CaptionsEngine.MLKIT_BASIC,
        CaptionsEngine.MOONSHINE,
    )

    // ------------------------------------------------------------------
    // Legacy build-flag-only overloads (settings UI before device facts)
    // ------------------------------------------------------------------

    /** Build-flag facts: a bundled ML Kit is treated as available (legacy view). */
    fun facts(
        engineFree: Boolean,
        moonshineBundled: Boolean = false,
        mlkitBundled: Boolean = false,
    ): CaptionsEngineFacts = CaptionsEngineFacts(
        engineFree = engineFree,
        mlkitBundled = mlkitBundled,
        moonshineBundled = moonshineBundled,
        moonshineModelPresent = moonshineBundled,
        mlkitAdvancedStatus =
            if (mlkitBundled && !engineFree) CaptionsEngineStatus.AVAILABLE else CaptionsEngineStatus.UNKNOWN,
        mlkitBasicStatus =
            if (mlkitBundled && !engineFree) CaptionsEngineStatus.AVAILABLE else CaptionsEngineStatus.UNKNOWN,
    )

    fun verdict(
        engine: CaptionsEngine,
        engineFree: Boolean,
        moonshineBundled: Boolean = false,
        mlkitBundled: Boolean = false,
    ): CaptionsEngineVerdict =
        verdict(engine, facts(engineFree, moonshineBundled, mlkitBundled))

    fun resolveAuto(
        engineFree: Boolean,
        moonshineBundled: Boolean = false,
        mlkitBundled: Boolean = false,
    ): CaptionsEngine = resolveAuto(facts(engineFree, moonshineBundled, mlkitBundled))
}
