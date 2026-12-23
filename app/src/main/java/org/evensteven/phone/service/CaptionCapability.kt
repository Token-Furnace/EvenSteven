package org.evensteven.phone.service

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
 * Pure choice of the caption model pack for this phone.
 *
 * STUB (Task B): Task A's real capability decision (NPU/GPU/CPU with
 * fallback, from device facts) is not in this tree yet, so this stub only
 * looks at which engines the build bundles: the Nemotron engine when it is
 * bundled, otherwise Moonshine, otherwise no downloadable pack. Task A
 * replaces this body (and may widen its inputs); callers must keep treating
 * [CaptionModelPack.NONE] as "offer no model download".
 */
object CaptionCapability {

    fun choose(
        nemotronEngineBundled: Boolean,
        moonshineEngineBundled: Boolean,
    ): CaptionModelPack = when {
        nemotronEngineBundled -> CaptionModelPack.NEMOTRON
        moonshineEngineBundled -> CaptionModelPack.MOONSHINE
        else -> CaptionModelPack.NONE
    }
}
