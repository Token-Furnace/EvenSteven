package org.evensteven.phone.telecom

import org.evensteven.phone.model.AudioRoute

/**
 * Pure data types moved out of `CellularCallManager` in #17 slice19 (types only;
 * the manager logic stays in :app).
 */
public data class ResolvedContact(
    val name: String,
    val photoUri: String?
)

/**
 * Enum-only audio-state signature for transition logging. Holds route classes,
 * the mute flag and supported route classes; never raw Telecom ints or call
 * identities.
 */
public data class LoggedAudioState(
    val route: AudioRoute,
    val muted: Boolean,
    val supported: Set<AudioRoute>
)
