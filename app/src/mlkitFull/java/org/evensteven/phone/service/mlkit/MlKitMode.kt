package org.evensteven.phone.service.mlkit

import org.evensteven.phone.sip.TranscriptionBackendId

/**
 * ML Kit speech recognition mode (#834, DESIGN-D 2), fixed per transcriber
 * instance.
 *
 * BASIC uses the traditional on-device speech model (Speech Services by
 * Google language packs). ADVANCED requests the Gemini-Nano/AICore GenAI mode.
 * The mode is a REQUEST, never a claim: no ML Kit API reports the mode that
 * actually ran, so evidence strings always say `requested=... actual=unknown`.
 */
enum class MlKitMode(val backendId: TranscriptionBackendId) {
    BASIC(TranscriptionBackendId.MLKIT_BASIC),
    ADVANCED(TranscriptionBackendId.MLKIT_ADVANCED),
    ;

    /** Stable label for logs/records (never transcript text). */
    val label: String get() = name
}
