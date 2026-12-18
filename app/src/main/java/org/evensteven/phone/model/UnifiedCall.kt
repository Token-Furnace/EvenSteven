package org.evensteven.phone.model

import androidx.annotation.StringRes
import org.evensteven.phone.R

/** App-side labels for the core-model [CallPhase]/[AudioRoute] enums (#11 slice 2). */
@get:StringRes
val CallPhase.labelRes: Int
    get() = when (this) {
        CallPhase.IDLE -> R.string.phase_ended
        CallPhase.DIALING -> R.string.phase_dialing
        CallPhase.RINGING -> R.string.phase_ringing
        CallPhase.INCOMING -> R.string.phase_incoming
        CallPhase.CONNECTING -> R.string.phase_connecting
        CallPhase.ACTIVE -> R.string.phase_active
        CallPhase.ON_HOLD -> R.string.phase_on_hold
        CallPhase.DISCONNECTING -> R.string.phase_disconnecting
        CallPhase.ENDED -> R.string.phase_ended
    }

@get:StringRes
val AudioRoute.labelRes: Int
    get() = when (this) {
        AudioRoute.EARPIECE -> R.string.audio_earpiece
        AudioRoute.SPEAKER -> R.string.audio_speaker
        AudioRoute.BLUETOOTH -> R.string.audio_bluetooth
        AudioRoute.WIRED_HEADSET -> R.string.audio_headset
    }

/**
 * Cellular caller-name precedence: conference > contact > CNAP > number > fallback.
 * CNAP is trimmed (the former primary-call policy); a non-blank contact or number
 * is returned untrimmed, and a blank contact falls through, matching both former
 * inline merges. A non-null [conference] label wins; the fallback tier is UNKNOWN.
 */
fun resolveCallerName(
    conference: String?,
    contact: String?,
    network: String?,
    number: String,
    fallback: String
): Pair<String, CallerNameSource> {
    if (conference != null) return conference to CallerNameSource.CONFERENCE
    val resolvedContact = contact?.takeIf { it.isNotBlank() }
    if (resolvedContact != null) return resolvedContact to CallerNameSource.CONTACT
    val trimmedNetwork = network?.trim().orEmpty()
    if (trimmedNetwork.isNotBlank()) return trimmedNetwork to CallerNameSource.NETWORK
    if (number.isNotBlank()) return number to CallerNameSource.NUMBER
    return fallback to CallerNameSource.UNKNOWN
}

