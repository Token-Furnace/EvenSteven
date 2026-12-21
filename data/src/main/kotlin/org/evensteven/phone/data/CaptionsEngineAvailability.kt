package org.evensteven.phone.data

import org.evensteven.phone.model.CaptionsEngine

/**
 * Honest availability of the captions ASR engines (#834, DESIGN-C 4.2).
 *
 * Pure and Android-free so it stays testable on the JVM: [verdict] answers
 * "can this build actually run engine X?" and [resolveAuto] applies the AUTO
 * order (DESIGN-C 4.2): MLKIT_ADVANCED if available, else MOONSHINE, else
 * MLKIT_BASIC; when no concrete engine is available AUTO itself resolves.
 *
 * In THIS slice no real ASR engine is bundled, so every concrete engine is
 * unavailable; [CaptionsEngine.AUTO] is always [Available] so it can resolve.
 * [engineFree] builds carry no Google dependencies, so ML Kit options are
 * never offered there and AUTO never resolves to an ML Kit value.
 */
sealed interface CaptionsEngineVerdict {
    data object Available : CaptionsEngineVerdict
    data class Unavailable(val reason: String) : CaptionsEngineVerdict

    /**
     * The engine exists in this build but needs a one-time on-device model
     * download (ML Kit Advanced). Provisioning is offered in settings only,
     * never mid-call; the download itself belongs to the engine backend.
     * No engine reports this yet - it arrives with the ML Kit backend.
     */
    data object NeedsProvisioning : CaptionsEngineVerdict
}

object CaptionsEngineAvailability {

    /**
     * Availability of [engine] in this build. [engineFree] marks the
     * engine-free build flavour: ML Kit options are never offered there
     * (no Google deps). [mlkitBundled] mirrors `-PmlkitEngine`: without it the
     * ML Kit backends are honestly unavailable even in a non-engineFree build.
     */
    fun verdict(
        engine: CaptionsEngine,
        engineFree: Boolean,
        moonshineBundled: Boolean = false,
        mlkitBundled: Boolean = false,
    ): CaptionsEngineVerdict =
        when (engine) {
            CaptionsEngine.AUTO -> CaptionsEngineVerdict.Available
            CaptionsEngine.MLKIT_BASIC, CaptionsEngine.MLKIT_ADVANCED ->
                if (engineFree) {
                    CaptionsEngineVerdict.Unavailable("not available in this build")
                } else if (mlkitBundled) {
                    CaptionsEngineVerdict.Available
                } else {
                    CaptionsEngineVerdict.Unavailable("engine not bundled in this build")
                }
            CaptionsEngine.MOONSHINE ->
                if (moonshineBundled) {
                    CaptionsEngineVerdict.Available
                } else {
                    CaptionsEngineVerdict.Unavailable("engine not bundled in this build")
                }
        }

    /**
     * AUTO resolution order (DESIGN-C 4.2): MLKIT_ADVANCED if available, else
     * MOONSHINE, else MLKIT_BASIC. Never returns an ML Kit value in
     * [engineFree] builds; with no concrete engine available this slice
     * resolves to [CaptionsEngine.AUTO] itself. Keep the order in this one
     * function so a later slice reorders a single line.
     */
    fun resolveAuto(
        engineFree: Boolean,
        moonshineBundled: Boolean = false,
        mlkitBundled: Boolean = false,
    ): CaptionsEngine {
        val candidates =
            listOf(
                CaptionsEngine.MLKIT_ADVANCED,
                CaptionsEngine.MOONSHINE,
                CaptionsEngine.MLKIT_BASIC,
            )
        for (engine in candidates) {
            if (verdict(engine, engineFree, moonshineBundled, mlkitBundled)
                    is CaptionsEngineVerdict.Available) return engine
        }
        return CaptionsEngine.AUTO
    }
}
